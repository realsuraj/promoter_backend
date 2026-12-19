package com.kiosk.backend;

final class AccessRoles {
  private AccessRoles() {}
  static final String PROMOTER_MANAGER = "PROMOTER_MANAGER";
  static final String INVENTORY_MANAGER = "INVENTORY_MANAGER";

  static boolean isPromoterManager(String role) {
    return isAdmin(role) || PROMOTER_MANAGER.equals(role);
  }
  static boolean isInventoryManager(String role) {
    return isAdmin(role) || INVENTORY_MANAGER.equals(role);
  }
  static final String ASM = "ASM";
  static final String STORE_MANAGER = "STORE_MANAGER";
  static final String FINANCE = "FINANCE";
  static boolean canUseFinance(String role) {
    return isAdmin(role) || FINANCE.equals(role);
  }
  static boolean canUseAdminSession(String role) {
    return isStaff(role) || FINANCE.equals(role) || ASM.equals(role);
  }
  static boolean isStaff(String role) {
    return isPromoterManager(role) || isInventoryManager(role);
  }
  static boolean isAdmin(String role) {
    return "ADMIN".equals(role) || "SUPER_ADMIN".equals(role);
  }
}
