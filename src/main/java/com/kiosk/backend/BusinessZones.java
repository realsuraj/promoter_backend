package com.kiosk.backend;

import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class BusinessZones {
  private static final Set<String> ZONES = Set.of(
      "WEST01", "SOUTH02", "EAST03", "NORTH04",
      "REST OF WEST07", "REST OF EAST10", "REST OF SOUTH12", "REST OF NORTH13");

  private BusinessZones() {}

  static String optional(Object raw) {
    if (raw == null || raw.toString().isBlank()) return null;
    if (!(raw instanceof String zone) || !ZONES.contains(zone))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid zone.");
    return zone;
  }
}
