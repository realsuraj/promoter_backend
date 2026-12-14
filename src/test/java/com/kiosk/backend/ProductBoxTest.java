package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductBoxTest {
  private static final String PRODUCTS = "/api/v1/admin/products";
  private static final Principal ADMIN = new Principal("admin", "admin", "ADMIN", "Administrator", null);
  private final ObjectMapper json = new ObjectMapper();
  private JdbcTemplate database;
  private MockMvc mvc;

  @BeforeEach void setUp() throws Exception {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:box-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    TestDatabaseSchema.populate(source);
    database = new JdbcTemplate(source);
    var audit = mock(AuditEvents.class);
    mvc = MockMvcBuilders.standaloneSetup(
        new ApiController(database, mock(TokenService.class), null, mock(LocationEvidenceService.class), audit),
        new BackOfficeInventoryController(database, audit)).build();
  }

  @Test void createsBoxedProductWithItsOwnFixedSize() throws Exception {
    var created = mvc.perform(post(PRODUCTS).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"Sample pack","totalPrice":199,"totalQuantity":10,"unitsPerBox":24}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsPerBox").value(24))
        .andExpect(jsonPath("$.totalQuantity").value(10)).andReturn();
    String id = json.readTree(created.getResponse().getContentAsString()).get("id").asText();

    mvc.perform(patch(PRODUCTS + "/" + id).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"Renamed pack","unitsPerBox":12}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Renamed pack"))
        .andExpect(jsonPath("$.unitsPerBox").value(24));
  }

  @Test void productsWithoutABoxStayUnboxed() throws Exception {
    var created = mvc.perform(post(PRODUCTS).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"Sample mini","role":"CHILD","parentIds":[]}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsPerBox").value(nullValue())).andReturn();
    String id = json.readTree(created.getResponse().getContentAsString()).get("id").asText();

    mvc.perform(patch(PRODUCTS + "/" + id).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"unitsPerBox":12}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsPerBox").value(nullValue()));
    mvc.perform(put("/api/v1/admin/back-office-inventory/locations/kiosk/products/" + id + "/stock")
            .requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON).content("""
                {"boxes":1,"expectedBoxes":0}
                """))
        .andExpect(status().isConflict());
  }

  @Test void rejectsInvalidBoxSizesBeforeCreatingTheProduct() throws Exception {
    for (String size : new String[] {"0", "-1", "2.5", "2147483648", "\"24\""}) {
      mvc.perform(post(PRODUCTS).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
              .content("""
                  {"name":"Sample mini","role":"CHILD","parentIds":[],"unitsPerBox":%s}
                  """.formatted(size)))
          .andExpect(status().isBadRequest());
    }
    assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM products", Integer.class));
  }
}
