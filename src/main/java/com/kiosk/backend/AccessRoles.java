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
  static final String HO = "HO";
  static final String BRAND_MANAGER = "BRAND_MANAGER";
  static boolean isFieldRole(String role) {
    return HO.equals(role) || BRAND_MANAGER.equals(role) || ASM.equals(role);
  }
  static boolean canManageField(String role) {
    return isAdmin(role) || HO.equals(role);
  }
  static final String FINANCE = "FINANCE";
  static boolean canUseFinance(String role) {
    return isAdmin(role) || FINANCE.equals(role);
  }
  static boolean canUseAdminSession(String role) {
    return isStaff(role) || FINANCE.equals(role) || isFieldRole(role);
  }
  static boolean isEmployee(String role) {
    return isStaff(role) || isFieldRole(role);
  }
  static boolean isStaff(String role) {
    return isPromoterManager(role) || isInventoryManager(role);
  }
  static boolean isAdmin(String role) {
    return "ADMIN".equals(role) || "SUPER_ADMIN".equals(role);
  }
}
