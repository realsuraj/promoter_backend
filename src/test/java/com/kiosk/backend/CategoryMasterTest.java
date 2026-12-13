package com.kiosk.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CategoryMasterTest {
  private static final String URL = "/api/v1/admin/categories";
  private static final Principal ADMIN = new Principal("admin", "admin", "ADMIN", "Administrator", null);
  private JdbcTemplate database;
  private MockMvc mvc;

  @BeforeEach void setup() throws Exception {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:categories;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    database = new JdbcTemplate(source);
    database.execute("DROP ALL OBJECTS");
    TestDatabaseSchema.populate(source);
    // Include the generic /admin/{resource} handler that produced the old 404/405 errors.
    mvc = MockMvcBuilders.standaloneSetup(
        new CategoryMasterController(new CategoryMasterService(database), mock(AuditEvents.class)),
        new ApiController(database, mock(TokenService.class), null, mock(LocationEvidenceService.class), mock(AuditEvents.class)))
        .build();
  }

  @Test void createsSharedCategoryAndListsItThroughTheSpecificRoute() throws Exception {
    mvc.perform(post(URL).requestAttr("principal", ADMIN)
            .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"  biscuit   wafers  \"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").isNotEmpty())
        .andExpect(jsonPath("$.name").value("biscuit wafers"));
    mvc.perform(get(URL).requestAttr("principal", ADMIN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].name").value("biscuit wafers"));
    assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM product_categories", Integer.class));
  }

  @Test void rejectsDuplicateAndBlankNamesWithoutAddingRows() throws Exception {
    database.update("INSERT INTO product_categories(id,name) VALUES('existing','Biscuit')");
    mvc.perform(post(URL).requestAttr("principal", ADMIN)
            .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" biscuit \"}"))
        .andExpect(status().isConflict());
    mvc.perform(post(URL).requestAttr("principal", ADMIN)
            .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"   \"}"))
        .andExpect(status().isBadRequest());
    assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM product_categories", Integer.class));
  }

  @Test void requiresAdminForBothCategoryEndpoints() throws Exception {
    var promoter = new Principal("promoter", "EMP002", "PROMOTER", "Promoter", "promoter");
    mvc.perform(get(URL).requestAttr("principal", promoter)).andExpect(status().isForbidden());
    mvc.perform(post(URL).requestAttr("principal", promoter)
            .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"biscuit\"}"))
        .andExpect(status().isForbidden());
    assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM product_categories", Integer.class));
  }
}
