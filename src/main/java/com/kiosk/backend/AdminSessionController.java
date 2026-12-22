package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.util.*;

@RestController
@RequestMapping("/api/v1/auth/admin")
class AdminSessionController {
  static final String COOKIE = "kiosk_admin_session";
  static final String COOKIE_PATH = "/api/v1/auth/admin";
  private final TokenService tokens;
  private final AuditEvents audit;

  AdminSessionController(TokenService tokens, AuditEvents audit) { this.tokens = tokens; this.audit = audit; }

  @Transactional
  @PostMapping(value="/login", consumes=MediaType.APPLICATION_JSON_VALUE)
  Map<String,Object> login(HttpServletRequest request, HttpServletResponse response,
      @RequestBody Map<String,String> body,
      @CookieValue(name=COOKIE,required=false) String previous) {
    sameSite(request);
    var result = tokens.login(Objects.toString(body.getOrDefault("username",body.get("login")), "").strip(),body.get("password"));
    requireAdmin(result);
    tokens.logout(previous);
    var user = (Map<?,?>) result.get("user");
    var actor = new Principal(user.get("id").toString(),user.get("login").toString(),user.get("role").toString(),
        user.get("name").toString(),null);
    audit.record(actor,AuditEvents.Action.SIGN_IN,AuditEvents.Resource.ADMIN,actor.id(),actor.name(),Map.of());
    return issue(request,response,result);
  }

  @Transactional
  @PostMapping(value="/refresh", consumes=MediaType.APPLICATION_JSON_VALUE)
  Map<String,Object> refresh(HttpServletRequest request, HttpServletResponse response,
      @CookieValue(name=COOKIE,required=false) String refresh) {
    sameSite(request);
    var result = tokens.refresh(refresh);
    requireAdmin(result);
    return issue(request,response,result);
  }

  @Transactional
  @PostMapping(value="/logout", consumes=MediaType.APPLICATION_JSON_VALUE)
  Map<String,Boolean> logout(HttpServletRequest request, HttpServletResponse response,
      @CookieValue(name=COOKIE,required=false) String refresh) {
    sameSite(request);
    tokens.logout(refresh);
    cookie(request,response,"",Duration.ZERO);
    response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
    return Map.of("ok",true);
  }

  private void requireAdmin(Map<String,Object> result) {
    if (!(result.get("user") instanceof Map<?,?> user) || !AccessRoles.canUseAdminSession(Objects.toString(user.get("role"),"")))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Administrator access required.");
  }

  private Map<String,Object> issue(HttpServletRequest request,HttpServletResponse response,Map<String,Object> result) {
    cookie(request,response,result.get("refreshToken").toString(),Duration.ofDays(30));
    response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
    var browser = new LinkedHashMap<>(result);
    browser.remove("refreshToken");
    return browser;
  }

  private void cookie(HttpServletRequest request,HttpServletResponse response,String value,Duration age) {
    response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from(COOKIE,value)
        .httpOnly(true).secure(request.isSecure()).sameSite("Strict").path(COOKIE_PATH).maxAge(age).build().toString());
  }

  private void sameSite(HttpServletRequest request) {
    if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Cross-site session requests are not allowed.");
  }
}
