package org.example.delivery.fulfillment;

import java.time.LocalDateTime;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** The network default is a work instruction from a manifest, never recipient consent. */
@Service
class ManifestHomeTasks {
    private static final String NETWORK_DEFAULT = "NETWORK_DEFAULT";
    private static final String INSERT_TASK = """
            INSERT INTO delivery_agreement(parcel_id, method, home_address, confirmation_source,
                                           confirmed_by, confirmed_at)
            SELECT p.id, 'HOME', e.address, :source, :actor, :now
            FROM inbound_expected e JOIN parcel p ON p.id=e.parcel_id
            WHERE e.batch_id=:batch AND p.network_id=:unit
              AND e.address IS NOT NULL AND CHAR_LENGTH(TRIM(e.address)) > 0
              AND NOT EXISTS (SELECT 1 FROM delivery_agreement a WHERE a.parcel_id=p.id)
            """;

    private final JdbcClient jdbc;

    ManifestHomeTasks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Called by the receipt transaction with the parcel row locked, before assignment. */
    void recordNetworkDefault(EmployeePrincipal actor, long batch, long parcel, LocalDateTime now) {
        insert(" AND p.id=:parcel", NETWORK_DEFAULT, actor, batch, now).param("parcel", parcel).update();
    }

    /** Preserve the demo's preflight: never place synthetic tasks on earlier waybills. */
    int recordSyntheticDefaults(EmployeePrincipal actor, long batch, LocalDateTime now) {
        return insert("""
                AND p.stage='EXPECTED'
                AND NOT EXISTS (SELECT 1 FROM inbound_expected old WHERE old.parcel_id=p.id AND old.batch_id<>e.batch_id)
                """, "SYNTHETIC", actor, batch, now).update();
    }

    boolean conflictsWithNetworkDefault(long parcel, String address) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM delivery_agreement a
                    WHERE a.active_parcel_id=:parcel AND a.confirmation_source=:source
                      AND NOT (CAST(a.home_address AS BINARY) <=> CAST(:address AS BINARY))
                )
                """).param("parcel", parcel).param("source", NETWORK_DEFAULT)
                .param("address", address).query(Boolean.class).single();
    }

    static ApiProblems.Failure addressConflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "DELIVERY_ADDRESS_CONFLICT",
                "本次预报地址与已记录的派送地址不一致，请核对上游清单后按正确批次收件。");
    }

    private JdbcClient.StatementSpec insert(String filter, String source, EmployeePrincipal actor,
                                             long batch, LocalDateTime now) {
        return jdbc.sql(INSERT_TASK + filter).param("source", source).param("actor", actor.accountId())
                .param("unit", actor.unitId()).param("batch", batch).param("now", now);
    }
}
