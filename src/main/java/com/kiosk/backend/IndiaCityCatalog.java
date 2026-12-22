package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Uses the same Indian city snapshot as the existing mobile city API fallback. */
final class IndiaCityCatalog {
  private static final Set<String> CITIES = load();

  private static Set<String> load() {
    try (var input = IndiaCityCatalog.class.getResourceAsStream("/india-locations.json")) {
      var data = new ObjectMapper().readTree(input);
      Set<String> cities = new HashSet<>();
      for (var state : data.get("states")) {
        for (var city : data.get("cities").path(state.get("iso2").asText())) {
          cities.add(city.asText() + ", " + state.get("name").asText());
        }
      }
      return Set.copyOf(cities);
    } catch (IOException error) {
      throw new IllegalStateException("Could not load Indian city catalog", error);
    }
  }

  static String require(Object value) {
    String city = Objects.toString(value, "").strip();
    if (!CITIES.contains(city)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a valid Indian city and state from the city list.");
    }
    return city;
  }
}
