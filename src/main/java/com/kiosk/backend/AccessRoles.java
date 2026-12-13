package com.kiosk.backend;

final class AccessRoles {
  private AccessRoles() {}
  static boolean isAdmin(String role) {
    return "ADMIN".equals(role) || "SUPER_ADMIN".equals(role);
  }
}
