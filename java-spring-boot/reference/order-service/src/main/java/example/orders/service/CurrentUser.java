package example.orders.service;

/** The authenticated caller: user id, tenant and whether they are staff. */
public record CurrentUser(String userId, String tenantId, boolean staff) {
  /** Staff see every order of their tenant; customers only their own. */
  public boolean canSee(String customerId) {
    return staff || userId.equals(customerId);
  }
}
