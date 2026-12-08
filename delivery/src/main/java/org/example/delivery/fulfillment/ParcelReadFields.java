package org.example.delivery.fulfillment;

public final class ParcelReadFields {
    public static final String ADDRESS = """
            COALESCE(NULLIF(TRIM(p.address), ''), NULLIF(CONCAT_WS(' ',
                NULLIF(TRIM(p.street), ''), NULLIF(TRIM(p.community), '')), '')) AS parcel_address
            """;
    public static final String ACTOR = """
            CASE WHEN a.id IS NULL THEN NULL
                 ELSE CONCAT(LEFT(COALESCE(w.display_name, u.name), 1), '**') END AS actor_name, a.role_code
            """;
    public static final String ACTOR_JOINS = """
            LEFT JOIN employee_account a ON a.id = e.actor_employee_id
            LEFT JOIN worker_profile w ON w.id = a.worker_id
            LEFT JOIN org_unit u ON u.id = a.unit_id
            """;

    private ParcelReadFields() {}

    public static String maskedPhone(String phone) {
        if (phone == null || !phone.matches("(?:[+]86)?[0-9]{11}")) {
            return null;
        }
        int start = phone.length() - 11;
        return phone.substring(start, start + 3) + "****" + phone.substring(phone.length() - 4);
    }
}
