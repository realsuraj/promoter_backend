package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.io.*;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/api/v1/admin/trackers/{tracker}")
class FieldTrackerController {
  private final JdbcTemplate db;
  private final PromoterPhotoFiles images;

  FieldTrackerController(JdbcTemplate db, PromoterPhotoFiles images) {
    this.db = db;
    this.images = images;
  }

  record Activity(Integer serial, Integer revision, String asmId, String asmName, String city,
                  LocalDate start, LocalDate end, String status, String purpose, String brand,
                  String store, String displayType, boolean removePhoto) {}

  private Principal authorize(HttpServletRequest request, String tracker) {
    if (!(request.getAttribute("principal") instanceof Principal actor)
        || !(AccessRoles.isAdmin(actor.role()) || AccessRoles.ASM.equals(actor.role())))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Tracker access required.");
    if (!Set.of("travel","visibility").contains(tracker))
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown tracker.");
    return actor;
  }

  @GetMapping
  Map<String,Object> list(HttpServletRequest request, @PathVariable String tracker, @RequestParam int year) {
    var actor = authorize(request,tracker);
    if (year < 1900 || year > 9999) throw invalid("Invalid year.");
    boolean admin = AccessRoles.isAdmin(actor.role());
    var rows = db.queryForList("""
        SELECT a.serial_no AS serial,a.revision,a.asm_id AS "asmId",COALESCE(u.display_name,a.asm_name) AS "asmName",
               a.city,a.start_date AS "start",a.end_date AS "end",a.status,a.purpose,a.brand,
               a.store_name AS store,a.display_type AS "displayType",a.photo IS NOT NULL AS "hasPhoto"
        FROM field_ops.activities a LEFT JOIN app_users u ON u.id=a.asm_id
        WHERE a.tracker=? AND a.start_date<=? AND a.end_date>=? AND (? OR a.asm_id=?)
        ORDER BY a.start_date,a.serial_no
        """,tracker,LocalDate.of(year,12,31),LocalDate.of(year,1,1),admin,actor.id());
    var people = db.queryForList("""
        SELECT id,display_name AS name,login FROM app_users WHERE role='ASM' AND (? OR id=?) ORDER BY display_name,id
        """,admin,actor.id());
    return Map.of("rows",rows,"people",people);
  }

  @GetMapping("/{serial}/photo")
  ResponseEntity<byte[]> photo(HttpServletRequest request, @PathVariable String tracker,@PathVariable int serial) {
    var actor = authorize(request,tracker);
    var results = db.queryForList("""
        SELECT photo FROM field_ops.activities WHERE tracker=? AND serial_no=?
          AND photo IS NOT NULL AND (? OR asm_id=?)
        """,byte[].class,tracker,serial,AccessRoles.isAdmin(actor.role()),actor.id());
    if (results.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Photo unavailable.");
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG).body(results.get(0));
  }

  @Transactional
  @PostMapping(consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
  Map<String,Integer> save(HttpServletRequest request,@PathVariable String tracker,
      @RequestPart("activity") Activity input,@RequestPart(value="photo",required=false) MultipartFile photo) {
    var actor = authorize(request,tracker);
    boolean admin = AccessRoles.isAdmin(actor.role()), travel = tracker.equals("travel");
    var statuses = travel ? Set.of("Planned","Completed","Cancelled") : Set.of("Planned","Live","Completed","Not executed");
    if (!statuses.contains(Objects.toString(input.status(),""))) throw invalid("Choose a valid status.");
    if (input.start()==null || input.end()==null || input.start().getYear()<1900 || input.end().getYear()>9999
        || input.end().isBefore(input.start())) throw invalid("Check the start and end dates.");
    var asmId = admin ? input.asmId() : actor.id();
    String name;
    if (asmId == null || asmId.isBlank()) {
      asmId = null;
      name = field(input.asmName(),160,"ASM name");
    } else {
      var people = db.queryForList("SELECT display_name FROM app_users WHERE id=? AND role='ASM'",String.class,asmId);
      if (people.isEmpty()) throw invalid("Choose an active ASM account.");
      name = people.get(0);
    }
    var city = field(input.city(),120,"city");
    var purpose = travel ? field(input.purpose(),500,"purpose") : null;
    var brand = travel ? null : field(input.brand(),120,"brand");
    var store = travel ? null : field(input.store(),160,"store");
    var display = travel ? null : field(input.displayType(),80,"display type");
    byte[] jpeg = null;
    if (photo != null) {
      if (travel) throw invalid("Photos are only available for store visibility.");
      var output = new ByteArrayOutputStream();
      try {
        if (!ImageIO.write(PromoterPhotoFiles.resized(images.read(photo),1600),"jpeg",output))
          throw invalid("Could not convert photo.");
      } catch (IOException error) { throw invalid("Could not read photo."); }
      jpeg = output.toByteArray();
    }
    var serial = input.serial();
    if (serial == null) {
      db.update("UPDATE field_ops.counters SET last_number=last_number+1 WHERE tracker=?",tracker);
      serial = db.queryForObject("SELECT last_number FROM field_ops.counters WHERE tracker=?",Integer.class,tracker);
      db.update("""
          INSERT INTO field_ops.activities(tracker,serial_no,asm_id,asm_name,city,start_date,end_date,status,
            purpose,brand,store_name,display_type,photo,updated_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
          """,tracker,serial,asmId,name,city,input.start(),input.end(),input.status(),purpose,brand,store,display,jpeg,actor.id());
    } else {
      int changed = db.update("""
          UPDATE field_ops.activities SET asm_id=?,asm_name=?,city=?,start_date=?,end_date=?,status=?,purpose=?,
            brand=?,store_name=?,display_type=?,photo=CASE WHEN ? THEN ? ELSE photo END,
            updated_by=?,updated_at=CURRENT_TIMESTAMP,revision=revision+1
          WHERE tracker=? AND serial_no=? AND revision=? AND (? OR asm_id=?)
          """,asmId,name,city,input.start(),input.end(),input.status(),purpose,brand,store,display,
          jpeg!=null || input.removePhoto(),jpeg,actor.id(),tracker,serial,input.revision(),admin,actor.id());
      if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,"Activity changed or unavailable. Refresh and try again.");
    }
    return Map.of("serial",serial);
  }

  private String field(String value,int max,String label) {
    String text = Objects.toString(value,"").strip();
    if (text.isEmpty() || text.length()>max) throw invalid("Enter "+label+" (up to "+max+" characters).");
    return text;
  }
  private ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);
  }
}
