package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Requires stopped writers/relay and a restorable V53 backup. Nontransactional MySQL DDL is not a rollback plan. */
public class V54__Unify_issue_cases_and_actions extends BaseJavaMigration {
    private static final String SOURCE_TABLES =
            "'inbound_quarantine','inbound_quarantine_review','parcel_exception','transfer_check','exception_action'";
    private static final String TABLE_GUARD = """
        SELECT (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                   AND table_type='BASE TABLE' AND table_name IN (%s))<>5
            OR EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
                       AND table_name IN ('issue_case','issue_action'))
            OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name='transfer_item' AND column_name IN ('network_id','authorization_status'))<>2
            OR EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
                       AND table_name IN ('delivery_agreement','delivery_result','delivery_attempt','parcel_authorization'))
            OR (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND non_unique=0
                 AND ((table_name='transfer_batch' AND index_name='uq_transfer_batch_network_id')
                   OR (table_name='transfer_item' AND index_name='uq_transfer_item_batch_id')
                   OR (table_name='inbound_receipt' AND index_name='uq_inbound_receipt_parcel_id')
                   OR (table_name='parcel_event' AND index_name='uq_parcel_event_parcel_id')))<>8
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND referenced_table_schema=DATABASE()
                  AND referenced_table_name IN (%s))<>3
            OR (SELECT COUNT(*) FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND referenced_table_schema=DATABASE()
                  AND referenced_column_name='id'
                  AND ((table_name='inbound_quarantine_review' AND column_name='quarantine_id'
                         AND referenced_table_name='inbound_quarantine')
                    OR (table_name IN ('transfer_check','exception_action') AND column_name='exception_id'
                         AND referenced_table_name='parcel_exception')))<>3
        """.formatted(SOURCE_TABLES,SOURCE_TABLES);

    private record Guard(String label, String sql) {}

    private static final List<Guard> GUARDS = List.of(
        new Guard("invalid raw inbound quarantine or report scope", """
            SELECT EXISTS (SELECT 1 FROM inbound_quarantine q
              LEFT JOIN inbound_batch b ON b.id=q.batch_id
              LEFT JOIN org_unit n ON n.id=b.network_id AND n.kind='NETWORK' AND n.parent_id IS NULL
              LEFT JOIN parcel p ON p.id=q.parcel_id
              LEFT JOIN inbound_receipt i ON i.id=q.receipt_id
              LEFT JOIN parcel_event scan ON scan.id=i.scan_event_id
              LEFT JOIN employee a ON a.id=q.reported_by
              LEFT JOIN operation_receipt o ON o.id=q.operation_receipt_id
              LEFT JOIN inbound_quarantine_review r ON r.quarantine_id=q.id
              WHERE q.id<=0 OR n.id IS NULL OR a.id IS NULL OR a.network_id<>b.network_id
                 OR o.id IS NULL OR BINARY o.actor_type<>'EMPLOYEE' OR o.actor_id<>q.reported_by
                 OR (q.parcel_id IS NOT NULL AND
                     (p.id IS NULL OR p.network_id<>b.network_id OR NOT (BINARY q.waybill_no<=>BINARY p.waybill_no)))
                 OR (q.receipt_id IS NOT NULL AND
                     (i.id IS NULL OR i.network_id<>b.network_id OR i.batch_id<>q.batch_id OR NOT (i.parcel_id<=>q.parcel_id)
                      OR i.received_by_employee_id<>q.reported_by OR scan.id IS NULL
                      OR NOT (scan.actor_employee_id<=>q.reported_by) OR NOT (scan.actor_unit_id<=>b.network_id)
                      OR NOT (scan.operation_receipt_id<=>q.operation_receipt_id) OR BINARY scan.event_type<>'INBOUND_QUARANTINED'))
                 OR NOT ((BINARY q.kind='MISSING_LABEL' AND q.parcel_id IS NULL AND q.receipt_id IS NULL
                              AND q.waybill_no IS NULL AND q.temporary_no IS NOT NULL)
                      OR (BINARY q.kind='UNLISTED' AND q.parcel_id IS NOT NULL AND q.receipt_id IS NULL)
                      OR (BINARY q.kind='DAMAGED' AND q.parcel_id IS NOT NULL AND q.receipt_id IS NOT NULL))
                 OR NOT ((BINARY q.status='UPSTREAM_REVIEW' AND r.quarantine_id IS NULL)
                      OR (BINARY q.status IN ('RELEASED','RETURNED','DAMAGED_CLOSED') AND r.quarantine_id IS NOT NULL
                          AND BINARY r.status=BINARY q.status)))
            """),
        new Guard("inbound review disagrees with its original case, recipient parcel, receipt or operation", """
            SELECT EXISTS (SELECT 1 FROM inbound_quarantine_review r
              LEFT JOIN inbound_quarantine q ON q.id=r.quarantine_id
              LEFT JOIN inbound_batch b ON b.id=q.batch_id
              LEFT JOIN inbound_batch t ON t.id=r.target_batch_id
              LEFT JOIN parcel p ON p.id=r.parcel_id
              LEFT JOIN inbound_receipt i ON i.id=r.receipt_id
              LEFT JOIN parcel_event e ON e.id=i.scan_event_id
              LEFT JOIN employee a ON a.id=r.reviewed_by
              LEFT JOIN operation_receipt o ON o.id=r.operation_receipt_id
              WHERE q.id IS NULL OR b.id IS NULL OR a.id IS NULL OR a.network_id<>b.network_id
                 OR o.id IS NULL OR BINARY o.actor_type<>'EMPLOYEE' OR o.actor_id<>r.reviewed_by
                 OR r.operation_receipt_id=q.operation_receipt_id
                 OR (r.parcel_id IS NOT NULL AND
                     (p.id IS NULL OR p.network_id<>b.network_id OR NOT (BINARY r.waybill_no<=>BINARY p.waybill_no)))
                 OR (r.receipt_id IS NOT NULL AND
                     (i.id IS NULL OR i.network_id<>b.network_id OR NOT (i.parcel_id<=>r.parcel_id)))
                 OR (r.target_batch_id IS NOT NULL AND (t.id IS NULL OR t.network_id<>b.network_id))
                 OR ((BINARY r.status='RELEASED' AND BINARY q.kind IN ('MISSING_LABEL','UNLISTED')
                           AND r.parcel_id IS NOT NULL AND r.waybill_no IS NOT NULL
                           AND r.receipt_id IS NOT NULL AND r.target_batch_id IS NOT NULL
                           AND (q.parcel_id IS NULL OR q.parcel_id=r.parcel_id)
                           AND i.batch_id=r.target_batch_id AND i.received_by_employee_id=r.reviewed_by AND e.id IS NOT NULL
                           AND e.actor_employee_id=r.reviewed_by AND e.actor_unit_id=b.network_id
                           AND e.parcel_id=r.parcel_id AND e.operation_receipt_id=r.operation_receipt_id
                           AND BINARY e.event_type='INBOUND_RECEIVED')
                      OR (BINARY r.status IN ('RETURNED','DAMAGED_CLOSED') AND r.target_batch_id IS NULL
                          AND (BINARY r.status='RETURNED' OR BINARY q.kind='DAMAGED')
                          AND (r.parcel_id<=>q.parcel_id) AND (r.receipt_id<=>q.receipt_id)
                          AND (BINARY r.waybill_no<=>BINARY q.waybill_no))) IS NOT TRUE)
            """),
        new Guard("exception uses an unrelated network, organization or handover", """
            SELECT EXISTS (SELECT 1 FROM parcel_exception x
              LEFT JOIN org_unit n ON n.id=x.network_id AND n.kind='NETWORK' AND n.parent_id IS NULL
              LEFT JOIN org_unit d ON d.id=x.discovered_unit_id
              LEFT JOIN org_unit h ON h.id=x.handling_unit_id
              LEFT JOIN org_unit u ON u.id=x.responsible_unit_id
              LEFT JOIN parcel p ON p.id=x.parcel_id
              LEFT JOIN inbound_batch b ON b.id=x.inbound_batch_id
              LEFT JOIN transfer_batch t ON t.id=x.transfer_batch_id
              LEFT JOIN custody_handover c ON c.event_id=x.last_handover_event_id
              LEFT JOIN parcel_event e ON e.id=c.event_id
              LEFT JOIN employee a ON a.id=x.responsible_employee_id
              LEFT JOIN employee m ON m.id=x.handler_id
              WHERE x.id<=0 OR n.id IS NULL OR d.id IS NULL OR h.id IS NULL
                 OR COALESCE(d.parent_id,d.id)<>x.network_id OR COALESCE(h.parent_id,h.id)<>x.network_id
                 OR (x.responsible_unit_id IS NOT NULL AND (u.id IS NULL OR COALESCE(u.parent_id,u.id)<>x.network_id))
                 OR (x.parcel_id IS NOT NULL AND (p.id IS NULL OR p.network_id<>x.network_id))
                 OR (x.inbound_batch_id IS NOT NULL AND (b.id IS NULL OR b.network_id<>x.network_id))
                 OR (x.transfer_batch_id IS NOT NULL AND (t.id IS NULL OR t.network_id<>x.network_id))
                 OR (x.responsible_employee_id IS NOT NULL AND (a.id IS NULL OR a.network_id<>x.network_id))
                 OR (x.handler_id IS NOT NULL AND (m.id IS NULL OR m.network_id<>x.network_id))
                 OR (x.last_handover_event_id IS NOT NULL AND (e.id IS NULL OR NOT (e.parcel_id<=>x.parcel_id))))
            """),
        new Guard("transfer check does not exactly identify its exception, batch/item or reporter", """
            SELECT EXISTS (SELECT 1 FROM transfer_check c
              LEFT JOIN parcel_exception x ON x.id=c.exception_id
              LEFT JOIN transfer_batch b ON b.id=c.batch_id
              LEFT JOIN transfer_item i ON i.id=c.item_id
              LEFT JOIN employee a ON a.id=c.checked_by
              LEFT JOIN operation_receipt o ON o.id=c.operation_receipt_id
              WHERE c.id<=0 OR x.id IS NULL OR b.id IS NULL OR b.network_id<>x.network_id
                 OR NOT (c.batch_id<=>x.transfer_batch_id AND c.parcel_id<=>x.parcel_id
                     AND BINARY c.difference_type=BINARY x.kind)
                 OR (c.item_id IS NOT NULL AND (i.id IS NULL OR i.network_id<>x.network_id
                     OR i.batch_id<>c.batch_id OR NOT (i.parcel_id<=>c.parcel_id)))
                 OR a.id IS NULL OR a.network_id<>x.network_id OR o.id IS NULL
                 OR BINARY o.actor_type<>'EMPLOYEE' OR o.actor_id<>c.checked_by
                 OR NOT ((BINARY c.difference_type IN ('DAMAGED','MISSING') AND c.item_id IS NOT NULL AND c.parcel_id IS NOT NULL)
                      OR (BINARY c.difference_type='WRONG' AND c.observed_waybill_no IS NOT NULL
                          AND CHAR_LENGTH(TRIM(c.observed_waybill_no))>0
                          AND ((c.item_id IS NULL AND c.parcel_id IS NULL) OR c.item_id IS NOT NULL))))
            """),
        new Guard("exception action uses an unproven event, parcel, return operation or physical transfer", """
            SELECT EXISTS (SELECT 1 FROM exception_action a
              LEFT JOIN parcel_exception x ON x.id=a.exception_id
              LEFT JOIN transfer_check c ON c.exception_id=x.id
              LEFT JOIN parcel_event e ON e.id=a.event_id
              LEFT JOIN parcel p ON p.id=e.parcel_id
              LEFT JOIN employee actor ON actor.id=a.actor_id
              LEFT JOIN org_unit event_unit ON event_unit.id=e.actor_unit_id
              LEFT JOIN transfer_item i ON i.batch_id=c.batch_id AND i.parcel_id=e.parcel_id
              LEFT JOIN custody_handover h ON h.event_id=e.id
              LEFT JOIN employee driver ON driver.id=h.from_employee_id
              LEFT JOIN operation_receipt op ON op.id=CASE
                  WHEN JSON_TYPE(JSON_EXTRACT(a.details,'$.operationReceiptId')) IN ('STRING','INTEGER')
                    AND REGEXP_LIKE(JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.operationReceiptId')),'^[1-9][0-9]{0,18}$','c')
                  THEN CAST(JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.operationReceiptId')) AS DECIMAL(19,0)) END
                AND BINARY JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.operationReceiptId'))=BINARY CAST(op.id AS CHAR)
                AND BINARY op.actor_type='EMPLOYEE' AND op.actor_id=a.actor_id AND BINARY op.command=BINARY a.action_type
              WHERE a.id<=0 OR x.id IS NULL
                 OR (a.actor_id IS NOT NULL AND (actor.id IS NULL OR actor.network_id<>x.network_id))
                 OR (a.event_id IS NOT NULL AND (e.id IS NULL OR p.id IS NULL OR p.network_id<>x.network_id
                       OR event_unit.id IS NULL OR COALESCE(event_unit.parent_id,event_unit.id)<>x.network_id
                       OR (NOT (e.parcel_id<=>x.parcel_id) AND NOT
                          (c.id IS NOT NULL AND BINARY c.difference_type='WRONG'
                           AND BINARY a.action_type IN ('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED')))))
                 OR (BINARY a.action_type IN ('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED')
                     AND JSON_EXTRACT(a.details,'$.waybillNo') IS NOT NULL
                     AND NOT (BINARY JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.waybillNo'))<=>
                         BINARY CASE WHEN e.id IS NOT NULL THEN p.waybill_no ELSE c.observed_waybill_no END))
                 OR (BINARY a.action_type IN ('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED') AND
                     ((op.id IS NOT NULL AND c.id IS NOT NULL AND BINARY c.difference_type IN ('DAMAGED','WRONG')
                      AND ((a.event_id IS NULL AND BINARY c.difference_type='WRONG' AND NOT EXISTS (
                            SELECT 1 FROM transfer_item actual JOIN parcel dp ON dp.id=actual.parcel_id
                            WHERE actual.batch_id=c.batch_id AND BINARY dp.waybill_no=BINARY c.observed_waybill_no))
                        OR (e.id IS NOT NULL AND BINARY e.event_type=BINARY a.action_type AND i.id IS NOT NULL
                           AND e.operation_receipt_id=op.id AND e.actor_employee_id=a.actor_id
                           AND i.network_id=x.network_id AND i.sent_event_id IS NOT NULL AND i.sent_event_id<e.id
                           AND (BINARY c.difference_type='DAMAGED' AND i.id=c.item_id
                             OR BINARY c.difference_type='WRONG' AND BINARY p.waybill_no=BINARY c.observed_waybill_no)
                           AND (BINARY a.action_type='TRANSFER_RETURN_CARRIED' AND h.event_id IS NULL
                             OR BINARY a.action_type='TRANSFER_RETURN_RECEIVED' AND i.returned_event_id=e.id
                                AND h.event_id IS NOT NULL AND h.to_kind='NETWORK' AND h.to_unit_id=x.network_id
                                AND ((h.from_kind='NETWORK' AND h.from_unit_id=x.network_id)
                                  OR (h.from_kind='WORKER' AND h.from_unit_id IS NULL AND driver.id IS NOT NULL
                                      AND driver.network_id=x.network_id AND driver.legacy_worker_kind='TRANSFER_DRIVER')))))) IS NOT TRUE)))
            """),
        new Guard("duplicate transfer return actions or physical return event", """
            SELECT EXISTS (SELECT 1 FROM exception_action WHERE BINARY action_type IN ('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED')
                           GROUP BY exception_id,action_type HAVING COUNT(*)>1)
                OR EXISTS (SELECT 1 FROM exception_action WHERE BINARY action_type='TRANSFER_RETURN_RECEIVED'
                           AND event_id IS NOT NULL GROUP BY event_id HAVING COUNT(*)>1)
            """)
    );

    private static final String CASE_DDL = """
        CREATE TABLE issue_case (
            id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            network_id BIGINT NOT NULL,
            category VARCHAR(16) NOT NULL,
            kind VARCHAR(32) NOT NULL,
            status VARCHAR(32) NOT NULL,
            version BIGINT NOT NULL DEFAULT 0,
            reported_parcel_id BIGINT,
            temp_no VARCHAR(64),
            reported_waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin,
            observed_waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin,
            inbound_batch_id BIGINT,
            initial_receipt_id BIGINT,
            transfer_batch_id BIGINT,
            transfer_item_id BIGINT,
            discovered_phase VARCHAR(32) NOT NULL,
            discovered_unit_id BIGINT NOT NULL,
            discovered_at DATETIME(6) NOT NULL,
            reporter_employee_id BIGINT,
            reported_at DATETIME(6),
            report_operation_id BIGINT,
            report_note VARCHAR(500),
            evidence_ref VARCHAR(255),
            linked_parcel_id BIGINT,
            last_handover_event_id BIGINT,
            responsible_unit_id BIGINT,
            responsible_employee_id BIGINT,
            handling_unit_id BIGINT NOT NULL,
            handler_employee_id BIGINT,
            due_at DATETIME(6),
            quarantine_id BIGINT,
            difference_id BIGINT,
            legacy_quarantine_id BIGINT,
            legacy_exception_id BIGINT,
            legacy_transfer_check_id BIGINT,
            active_quarantine_parcel_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN category='INBOUND' AND status='UPSTREAM_REVIEW' THEN reported_parcel_id END) STORED,
            quarantine_report_operation_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN category='INBOUND' THEN report_operation_id END) STORED,
            quarantine_temp_no VARCHAR(64) GENERATED ALWAYS AS
                (CASE WHEN category='INBOUND' THEN temp_no END) STORED,
            exception_temp_no VARCHAR(64) GENERATED ALWAYS AS
                (CASE WHEN category<>'INBOUND' THEN temp_no END) STORED,
            transfer_report_operation_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN category='TRANSFER' THEN report_operation_id END) STORED,
            CONSTRAINT uq_i_case_network UNIQUE(network_id,id),
            CONSTRAINT uq_i_case_transfer UNIQUE(network_id,id,transfer_batch_id),
            CONSTRAINT uq_i_case_q_alias UNIQUE(quarantine_id),
            CONSTRAINT uq_i_case_diff_alias UNIQUE(difference_id),
            CONSTRAINT uq_i_case_q_legacy UNIQUE(legacy_quarantine_id),
            CONSTRAINT uq_i_case_e_legacy UNIQUE(legacy_exception_id),
            CONSTRAINT uq_i_case_c_legacy UNIQUE(legacy_transfer_check_id),
            CONSTRAINT uq_i_case_q_pending UNIQUE(active_quarantine_parcel_id),
            CONSTRAINT uq_i_case_q_temp UNIQUE(quarantine_temp_no),
            CONSTRAINT uq_i_case_e_temp UNIQUE(network_id,exception_temp_no),
            CONSTRAINT uq_i_case_q_op UNIQUE(quarantine_report_operation_id),
            CONSTRAINT uq_i_case_c_op_item UNIQUE(transfer_report_operation_id,transfer_item_id),
            KEY ix_i_case_work (network_id,handling_unit_id,status,due_at,id),
            KEY ix_i_case_due (status,due_at,id),
            KEY ix_i_case_linked (network_id,linked_parcel_id,category,kind,status,id),
            KEY ix_i_case_inbound (network_id,inbound_batch_id,id),
            KEY ix_i_case_batch (transfer_batch_id,transfer_item_id,id),
            KEY ix_i_case_observed (transfer_batch_id,observed_waybill_no,id),
            KEY ix_i_case_queue (reported_parcel_id,category,kind,status,id),
            CONSTRAINT fk_i_case_network FOREIGN KEY(network_id) REFERENCES org_unit(id),
            CONSTRAINT fk_i_case_report_parcel FOREIGN KEY(network_id,reported_parcel_id) REFERENCES parcel(network_id,id),
            CONSTRAINT fk_i_case_linked_parcel FOREIGN KEY(network_id,linked_parcel_id) REFERENCES parcel(network_id,id),
            CONSTRAINT fk_i_case_inbound FOREIGN KEY(network_id,inbound_batch_id) REFERENCES inbound_batch(network_id,id),
            CONSTRAINT fk_i_case_receipt_net FOREIGN KEY(network_id,initial_receipt_id) REFERENCES inbound_receipt(network_id,id),
            CONSTRAINT fk_i_case_receipt_parcel FOREIGN KEY(reported_parcel_id,initial_receipt_id) REFERENCES inbound_receipt(parcel_id,id),
            CONSTRAINT fk_i_case_transfer FOREIGN KEY(network_id,transfer_batch_id) REFERENCES transfer_batch(network_id,id),
            CONSTRAINT fk_i_case_item_batch FOREIGN KEY(transfer_batch_id,transfer_item_id) REFERENCES transfer_item(batch_id,id),
            CONSTRAINT fk_i_case_item_parcel FOREIGN KEY(reported_parcel_id,transfer_item_id) REFERENCES transfer_item(parcel_id,id),
            CONSTRAINT fk_i_case_unit_discovered FOREIGN KEY(discovered_unit_id) REFERENCES org_unit(id),
            CONSTRAINT fk_i_case_unit_responsible FOREIGN KEY(responsible_unit_id) REFERENCES org_unit(id),
            CONSTRAINT fk_i_case_unit_handling FOREIGN KEY(handling_unit_id) REFERENCES org_unit(id),
            CONSTRAINT fk_i_case_reporter FOREIGN KEY(network_id,reporter_employee_id) REFERENCES employee(network_id,id),
            CONSTRAINT fk_i_case_responsible FOREIGN KEY(network_id,responsible_employee_id) REFERENCES employee(network_id,id),
            CONSTRAINT fk_i_case_handler FOREIGN KEY(network_id,handler_employee_id) REFERENCES employee(network_id,id),
            CONSTRAINT fk_i_case_op FOREIGN KEY(report_operation_id) REFERENCES operation_receipt(id),
            CONSTRAINT fk_i_case_handover FOREIGN KEY(last_handover_event_id) REFERENCES custody_handover(event_id),
            CONSTRAINT fk_i_case_handover_parcel FOREIGN KEY(reported_parcel_id,last_handover_event_id)
                REFERENCES parcel_event(parcel_id,id),
            CONSTRAINT ck_i_case_base CHECK ((BINARY category IN ('INBOUND','TRANSFER','DELIVERY','RETENTION','INTERCEPT','LEGACY')
                 AND (last_handover_event_id IS NULL OR reported_parcel_id IS NOT NULL)
                 AND (initial_receipt_id IS NULL OR (reported_parcel_id IS NOT NULL AND inbound_batch_id IS NOT NULL))
                 AND (transfer_item_id IS NULL OR (transfer_batch_id IS NOT NULL AND reported_parcel_id IS NOT NULL))
                 AND (quarantine_id IS NULL OR (category='INBOUND' AND quarantine_id>0))
                 AND (difference_id IS NULL OR (category='TRANSFER' AND difference_id>0))
                 AND (legacy_quarantine_id IS NULL OR (quarantine_id IS NOT NULL AND legacy_quarantine_id=quarantine_id))
                 AND (legacy_exception_id IS NULL OR category<>'INBOUND')
                 AND (legacy_transfer_check_id IS NULL OR (difference_id IS NOT NULL AND legacy_transfer_check_id=difference_id))) IS TRUE),
            CONSTRAINT ck_i_case_inbound CHECK ((category<>'INBOUND' OR (
                 status IN ('UPSTREAM_REVIEW','RELEASED','RETURNED','DAMAGED_CLOSED')
                 AND inbound_batch_id IS NOT NULL AND transfer_batch_id IS NULL AND transfer_item_id IS NULL
                 AND reporter_employee_id IS NOT NULL AND reported_at IS NOT NULL AND report_operation_id IS NOT NULL
                 AND report_note IS NOT NULL AND observed_waybill_no IS NULL
                 AND ((kind='MISSING_LABEL' AND reported_parcel_id IS NULL AND reported_waybill_no IS NULL
                         AND initial_receipt_id IS NULL AND temp_no IS NOT NULL)
                   OR (kind='UNLISTED' AND reported_parcel_id IS NOT NULL AND reported_waybill_no IS NOT NULL AND initial_receipt_id IS NULL)
                   OR (kind='DAMAGED' AND reported_parcel_id IS NOT NULL AND reported_waybill_no IS NOT NULL AND initial_receipt_id IS NOT NULL))
                )) IS TRUE),
            CONSTRAINT ck_i_case_transfer CHECK ((category<>'TRANSFER' OR (
                 transfer_batch_id IS NOT NULL AND report_operation_id IS NOT NULL
                 AND reporter_employee_id IS NOT NULL AND reported_at IS NOT NULL
                 AND ((kind IN ('DAMAGED','MISSING') AND transfer_item_id IS NOT NULL AND reported_parcel_id IS NOT NULL)
                    OR (kind='WRONG' AND observed_waybill_no IS NOT NULL AND CHAR_LENGTH(TRIM(observed_waybill_no))>0
                         AND (transfer_item_id IS NOT NULL OR reported_parcel_id IS NULL)))
                )) IS TRUE)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """;

    private static final String ACTION_DDL = """
        CREATE TABLE issue_action (
            id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            network_id BIGINT NOT NULL,
            issue_id BIGINT NOT NULL,
            action_type VARCHAR(32) NOT NULL,
            event_id BIGINT,
            actor_employee_id BIGINT,
            acted_at DATETIME(6) NOT NULL,
            operation_receipt_id BIGINT,
            reason VARCHAR(500),
            details JSON,
            result_status VARCHAR(32),
            decision VARCHAR(16),
            review_evidence VARCHAR(500),
            verified_at DATETIME(6),
            resolved_parcel_id BIGINT,
            resolved_waybill_no VARCHAR(64) COLLATE utf8mb4_0900_bin,
            resolved_receipt_id BIGINT,
            target_batch_id BIGINT,
            resolved_transfer_batch_id BIGINT,
            resolved_transfer_item_id BIGINT,
            legacy_review_quarantine_id BIGINT,
            legacy_exception_action_id BIGINT,
            review_issue_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN action_type='INBOUND_REVIEW' THEN issue_id END) STORED,
            review_operation_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN action_type='INBOUND_REVIEW' THEN operation_receipt_id END) STORED,
            received_transfer_event_id BIGINT GENERATED ALWAYS AS
                (CASE WHEN action_type='TRANSFER_RETURN_RECEIVED' THEN event_id END) STORED,
            CONSTRAINT uq_i_action_legacy_review UNIQUE(legacy_review_quarantine_id),
            CONSTRAINT uq_i_action_legacy_exception UNIQUE(legacy_exception_action_id),
            CONSTRAINT uq_i_action_terminal_review UNIQUE(review_issue_id),
            CONSTRAINT uq_i_action_review_op UNIQUE(review_operation_id),
            CONSTRAINT uq_i_action_single_return_event UNIQUE(received_transfer_event_id),
            KEY ix_i_action_timeline (issue_id,acted_at,id),
            KEY ix_i_action_case_type (issue_id,action_type,id),
            KEY ix_i_action_resolved (network_id,resolved_parcel_id,acted_at,id),
            CONSTRAINT fk_i_action_issue FOREIGN KEY(network_id,issue_id) REFERENCES issue_case(network_id,id),
            CONSTRAINT fk_i_action_case_transfer FOREIGN KEY(network_id,issue_id,resolved_transfer_batch_id)
                REFERENCES issue_case(network_id,id,transfer_batch_id),
            CONSTRAINT fk_i_action_actor FOREIGN KEY(network_id,actor_employee_id) REFERENCES employee(network_id,id),
            CONSTRAINT fk_i_action_op FOREIGN KEY(operation_receipt_id) REFERENCES operation_receipt(id),
            CONSTRAINT fk_i_action_parcel FOREIGN KEY(network_id,resolved_parcel_id) REFERENCES parcel(network_id,id),
            CONSTRAINT fk_i_action_event FOREIGN KEY(resolved_parcel_id,event_id) REFERENCES parcel_event(parcel_id,id),
            CONSTRAINT fk_i_action_receipt_net FOREIGN KEY(network_id,resolved_receipt_id) REFERENCES inbound_receipt(network_id,id),
            CONSTRAINT fk_i_action_receipt_parcel FOREIGN KEY(resolved_parcel_id,resolved_receipt_id) REFERENCES inbound_receipt(parcel_id,id),
            CONSTRAINT fk_i_action_target_batch FOREIGN KEY(network_id,target_batch_id) REFERENCES inbound_batch(network_id,id),
            CONSTRAINT fk_i_action_item_batch FOREIGN KEY(resolved_transfer_batch_id,resolved_transfer_item_id)
                REFERENCES transfer_item(batch_id,id),
            CONSTRAINT fk_i_action_item_parcel FOREIGN KEY(resolved_parcel_id,resolved_transfer_item_id)
                REFERENCES transfer_item(parcel_id,id),
            CONSTRAINT ck_i_action_base CHECK ((event_id IS NULL OR resolved_parcel_id IS NOT NULL)
                AND (resolved_receipt_id IS NULL OR resolved_parcel_id IS NOT NULL)
                AND ((resolved_transfer_item_id IS NULL AND resolved_transfer_batch_id IS NULL)
                  OR (resolved_transfer_item_id IS NOT NULL AND resolved_transfer_batch_id IS NOT NULL
                      AND resolved_parcel_id IS NOT NULL AND event_id IS NOT NULL
                      AND action_type IN ('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED')))
                AND (action_type NOT IN ('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED') OR
                  ((event_id IS NULL AND resolved_parcel_id IS NULL) OR resolved_transfer_item_id IS NOT NULL))),
            CONSTRAINT ck_i_action_review CHECK ((
                (action_type='INBOUND_REVIEW' AND reason IS NULL AND details IS NULL
                  AND actor_employee_id IS NOT NULL AND operation_receipt_id IS NOT NULL
                  AND review_evidence IS NOT NULL AND verified_at IS NOT NULL
                  AND legacy_exception_action_id IS NULL
                  AND ((decision='RELEASE' AND result_status='RELEASED' AND resolved_parcel_id IS NOT NULL
                        AND resolved_waybill_no IS NOT NULL AND resolved_receipt_id IS NOT NULL AND target_batch_id IS NOT NULL
                        AND event_id IS NOT NULL)
                     OR (target_batch_id IS NULL AND ((decision='RETURN' AND result_status='RETURNED')
                          OR (decision='WRITEOFF' AND result_status='DAMAGED_CLOSED')))))
                OR (action_type<>'INBOUND_REVIEW' AND reason IS NOT NULL AND details IS NOT NULL
                    AND decision IS NULL AND review_evidence IS NULL AND verified_at IS NULL
                    AND legacy_review_quarantine_id IS NULL)
                ) IS TRUE)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """;

    private record Field(String name, String expression, boolean bytes) {
        private static Field parse(String entry) {
            var pair=entry.split("=",2);
            var name=pair[0];
            return new Field(name.startsWith("$") ? name.substring(1) : name,pair[1],name.startsWith("$"));
        }
        String exact() {
            String cast=bytes ? "BINARY " : "";
            return "(" + cast + "actual." + name + "<=>" + cast + "expected." + name + ")";
        }
    }

    /** One projection is used both to copy and to check each mapped source field against the actual target row. */
    private record Projection(String target, String readFrom, List<Field> fields) {
        static Projection read(String target, String from, String... fields) {
            return new Projection(target,from,java.util.Arrays.stream(fields).map(Field::parse).toList());
        }
        String select() {
            return "SELECT "+join(fields.stream().map(f -> f.expression()+" AS "+f.name()).toList(),", ")+ " "+readFrom;
        }
        String copy() {
            return "INSERT INTO "+target+"("+join(fields.stream().map(Field::name).toList(),",")+") "+select();
        }
        String mismatch() {
            return "SELECT EXISTS (SELECT 1 FROM ("+select()+") expected LEFT JOIN "+target+
                    " actual ON actual.id=expected.id WHERE actual.id IS NULL OR NOT ("+
                    join(fields.stream().map(Field::exact).toList()," AND ")+"))";
        }
    }

    private static String join(List<String> strings, String delim) { return String.join(delim,strings); }

    private static Projection legacyException() {
        return Projection.read("issue_case","""
            FROM parcel_exception x LEFT JOIN transfer_check c ON c.exception_id=x.id ORDER BY x.id
            """,
            "id=x.id", "network_id=x.network_id",
            "$category=CASE WHEN c.id IS NOT NULL THEN 'TRANSFER' WHEN BINARY x.kind='DELIVERY_PROBLEM' THEN 'DELIVERY'"
                +" WHEN BINARY x.kind IN ('RETENTION_6H_UNASSIGNED','RETENTION_24H_UNDELIVERED') THEN 'RETENTION'"
                +" WHEN BINARY x.kind IN ('INTERCEPT_REFUND','REROUTE_REQUEST') THEN 'INTERCEPT' ELSE 'LEGACY' END",
            "$kind=x.kind", "$status=x.status", "version=x.version", "reported_parcel_id=x.parcel_id",
            "$temp_no=x.temp_no", "$observed_waybill_no=c.observed_waybill_no", "inbound_batch_id=x.inbound_batch_id",
            "transfer_batch_id=x.transfer_batch_id", "transfer_item_id=c.item_id", "$discovered_phase=x.discovered_phase",
            "discovered_unit_id=x.discovered_unit_id", "discovered_at=x.discovered_at",
            "reporter_employee_id=c.checked_by", "reported_at=c.checked_at", "report_operation_id=c.operation_receipt_id",
            "linked_parcel_id=x.parcel_id", "last_handover_event_id=x.last_handover_event_id",
            "responsible_unit_id=x.responsible_unit_id", "responsible_employee_id=x.responsible_employee_id",
            "handling_unit_id=x.handling_unit_id", "handler_employee_id=x.handler_id", "due_at=x.due_at",
            "difference_id=c.id", "legacy_exception_id=x.id", "legacy_transfer_check_id=c.id");
    }

    private static Projection legacyQuarantine(long base) {
        return Projection.read("issue_case","""
            FROM inbound_quarantine q JOIN inbound_batch b ON b.id=q.batch_id
            LEFT JOIN inbound_quarantine_review r ON r.quarantine_id=q.id ORDER BY q.id
            """,
            "id="+base+"+ROW_NUMBER() OVER(ORDER BY q.id)", "network_id=b.network_id", "$category='INBOUND'",
            "$kind=q.kind", "$status=q.status", "version=0", "reported_parcel_id=q.parcel_id",
            "$reported_waybill_no=q.waybill_no", "$temp_no=q.temporary_no", "inbound_batch_id=q.batch_id",
            "initial_receipt_id=q.receipt_id", "$discovered_phase='INBOUND'", "discovered_unit_id=b.network_id",
            "discovered_at=q.reported_at", "reporter_employee_id=q.reported_by", "reported_at=q.reported_at",
            "report_operation_id=q.operation_receipt_id", "$report_note=q.note", "$evidence_ref=q.evidence_ref",
            "linked_parcel_id=COALESCE(r.parcel_id,q.parcel_id)", "handling_unit_id=b.network_id",
            "quarantine_id=q.id", "legacy_quarantine_id=q.id");
    }

    private static final String RETURN_TYPES = "('TRANSFER_RETURN_RECEIVED','TRANSFER_RETURN_CARRIED')";
    private static final String RAW_OP = "JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.operationReceiptId'))";
    private static final String RAW_WAYBILL = "JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.waybillNo'))";

    private static Projection legacyAction() {
        return Projection.read("issue_action",("""
            FROM exception_action a JOIN parcel_exception x ON x.id=a.exception_id
            LEFT JOIN transfer_check c ON c.exception_id=x.id
            LEFT JOIN parcel_event e ON e.id=a.event_id
            LEFT JOIN parcel p ON p.id=e.parcel_id
            LEFT JOIN transfer_item i ON i.batch_id=c.batch_id AND i.parcel_id=e.parcel_id
                AND BINARY a.action_type IN %s
            LEFT JOIN operation_receipt op ON op.id=CASE
                WHEN JSON_TYPE(JSON_EXTRACT(a.details,'$.operationReceiptId')) IN ('STRING','INTEGER')
                      AND REGEXP_LIKE(%s,'^[1-9][0-9]{0,18}$','c')
                THEN CAST(%s AS DECIMAL(19,0)) END
                AND BINARY JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.operationReceiptId'))=BINARY CAST(op.id AS CHAR)
                AND BINARY a.action_type IN %s AND BINARY op.command=BINARY a.action_type
                AND BINARY op.actor_type='EMPLOYEE' AND op.actor_id=a.actor_id
            ORDER BY a.id
            """).formatted(RETURN_TYPES,RAW_OP,RAW_OP,RETURN_TYPES),
            "id=a.id", "network_id=x.network_id", "issue_id=x.id", "$action_type=a.action_type",
            "event_id=a.event_id", "actor_employee_id=a.actor_id", "acted_at=a.acted_at",
            "operation_receipt_id=COALESCE(e.operation_receipt_id,CASE WHEN BINARY a.action_type='STATION_ARRIVAL_REJECTED'"
                +" AND a.actor_id=c.checked_by AND a.acted_at=c.checked_at"
                +" AND BINARY JSON_UNQUOTE(JSON_EXTRACT(a.details,'$.batchId'))=BINARY CAST(c.batch_id AS CHAR)"
                +" THEN c.operation_receipt_id END,op.id)",
            "$reason=a.reason", "$details=a.details", "resolved_parcel_id=e.parcel_id",
            "$resolved_waybill_no=CASE WHEN BINARY a.action_type IN "+RETURN_TYPES
                +" THEN CASE WHEN e.id IS NOT NULL THEN p.waybill_no "
                +" WHEN JSON_TYPE(JSON_EXTRACT(a.details,'$.waybillNo'))='STRING' AND BINARY "
                +RAW_WAYBILL+"=BINARY c.observed_waybill_no THEN c.observed_waybill_no END END",
            "resolved_transfer_batch_id=i.batch_id", "resolved_transfer_item_id=i.id", "legacy_exception_action_id=a.id");
    }

    private static Projection legacyReview(long base) {
        return Projection.read("issue_action","""
            FROM inbound_quarantine_review r JOIN issue_case c ON c.legacy_quarantine_id=r.quarantine_id
            LEFT JOIN inbound_receipt i ON i.id=r.receipt_id ORDER BY r.quarantine_id
            """,
            "id="+base+"+ROW_NUMBER() OVER(ORDER BY r.quarantine_id)", "network_id=c.network_id", "issue_id=c.id",
            "$action_type='INBOUND_REVIEW'",
            """
            event_id=CASE WHEN r.status='RELEASED' THEN i.scan_event_id ELSE (
                SELECT MIN(e.id) FROM parcel_event e WHERE e.operation_receipt_id=r.operation_receipt_id
                  AND e.parcel_id=r.parcel_id AND e.actor_employee_id=r.reviewed_by
                  AND BINARY e.event_type=CASE WHEN r.status='RETURNED' THEN 'INBOUND_RETURNED_UPSTREAM'
                                               ELSE 'INBOUND_DAMAGE_CLOSED' END
                  AND BINARY JSON_UNQUOTE(JSON_EXTRACT(e.details,'$.quarantineId'))=BINARY CAST(r.quarantine_id AS CHAR)
                HAVING COUNT(*)=1) END
            """,
            "actor_employee_id=r.reviewed_by", "acted_at=r.reviewed_at", "operation_receipt_id=r.operation_receipt_id",
            "$result_status=r.status", "$decision=CASE r.status WHEN 'RELEASED' THEN 'RELEASE' "
                +"WHEN 'RETURNED' THEN 'RETURN' WHEN 'DAMAGED_CLOSED' THEN 'WRITEOFF' END",
            "$review_evidence=r.evidence", "verified_at=r.verified_at", "resolved_parcel_id=r.parcel_id",
            "$resolved_waybill_no=r.waybill_no", "resolved_receipt_id=r.receipt_id", "target_batch_id=r.target_batch_id",
            "legacy_review_quarantine_id=r.quarantine_id");
    }

    @Override public boolean canExecuteInTransaction() { return false; }

    @Override public Integer getChecksum() {
        var crc=new CRC32();
        var payload=new StringBuilder("v54/guarded-namespace-highwater-1")
                .append(TABLE_GUARD).append(CASE_DDL).append(ACTION_DDL);
        GUARDS.forEach(g -> payload.append(g.label()).append(g.sql()));
        for (var p : List.of(legacyException(),legacyQuarantine(0),legacyAction(),legacyReview(0))) {
            payload.append(p.copy()).append(p.mismatch());
        }
        crc.update(payload.toString().getBytes(StandardCharsets.UTF_8));
        return (int)crc.getValue();
    }

    @Override public void migrate(Context context) throws Exception {
        try (var sql=context.getConnection().createStatement()) {
            reject(sql,TABLE_GUARD,"not a clean V53 schema or unexpected source-table references");
            for (var g : GUARDS) reject(sql,g.sql(),g.label());

            // The two public aliases resolve explicitly. The high-water keeps every future canonical ID
            // available as its new stored alias even if the old namespaces had different/deleted IDs.
            long caseBase=highWater(sql,List.of("parcel_exception","inbound_quarantine","transfer_check"));
            long actionBase=highWater(sql,List.of("exception_action"));
            long quarantineRows=number(sql,"SELECT COUNT(*) FROM inbound_quarantine");
            long reviewRows=number(sql,"SELECT COUNT(*) FROM inbound_quarantine_review");
            long expectedCases=plus(quarantineRows,number(sql,"SELECT COUNT(*) FROM parcel_exception"));
            long expectedActions=plus(reviewRows,number(sql,"SELECT COUNT(*) FROM exception_action"));
            long nextCase=plus(plus(caseBase,quarantineRows),1);
            long nextAction=plus(plus(actionBase,reviewRows),1);

            sql.execute(CASE_DDL);
            sql.execute(ACTION_DDL);
            var cases=List.of(legacyException(),legacyQuarantine(caseBase));
            var actions=List.of(legacyAction(),legacyReview(actionBase));
            for (var p:cases) sql.execute(p.copy());
            for (var p:actions) sql.execute(p.copy());
            for (var p:cases) reject(sql,p.mismatch(),"issue case field copy does not match its source");
            for (var p:actions) reject(sql,p.mismatch(),"issue action field copy does not match its source");
            reject(sql,"""
                SELECT EXISTS (SELECT 1 FROM inbound_quarantine q JOIN issue_case c ON c.legacy_quarantine_id=q.id
                    WHERE NOT (c.active_quarantine_parcel_id<=>q.active_parcel_id))
                ""","active inbound quarantine uniqueness projection changed");

            // Projection IDs are injective within each table. The reverse counts prohibit unmatched target rows.
            if (number(sql,"SELECT COUNT(*) FROM issue_case")!=expectedCases
                    || number(sql,"SELECT COUNT(*) FROM issue_action")!=expectedActions
                    || number(sql,"SELECT COUNT(*) FROM issue_case WHERE legacy_transfer_check_id IS NOT NULL")
                       !=number(sql,"SELECT COUNT(*) FROM transfer_check")) {
                throw failure("source and target row counts differ");
            }
            sql.execute("ALTER TABLE issue_case AUTO_INCREMENT="+nextCase);
            sql.execute("ALTER TABLE issue_action AUTO_INCREMENT="+nextAction);

            // These are the only three incoming FKs. Verify before removing any source.
            for (var table:List.of("inbound_quarantine_review","transfer_check","exception_action",
                                  "inbound_quarantine","parcel_exception")) {
                sql.execute("DROP TABLE "+table);
            }
        }
    }

    private static long highWater(Statement sql, List<String> tables) throws SQLException {
        long high=0;
        for (var table:tables) {
            high=Math.max(high,number(sql,"SELECT COALESCE(MAX(id),0) FROM "+table));
            var next=number(sql,"SELECT COALESCE(MAX(AUTO_INCREMENT),1) FROM information_schema.tables"+
                    " WHERE table_schema=DATABASE() AND table_name='"+table+"'");
            high=Math.max(high,next-1);
        }
        return high;
    }

    private static long plus(long a,long b) throws SQLException {
        try { return Math.addExact(a,b); }
        catch (ArithmeticException tooLarge) { throw failure("source ID namespace exhausted"); }
    }

    private static long number(Statement sql,String query) throws SQLException {
        try (var r=sql.executeQuery(query)) {
            if (!r.next()) throw failure("verification query returned no data");
            var value=r.getBigDecimal(1);
            if (value==null) throw failure("verification query returned NULL");
            try { return value.longValueExact(); }
            catch (ArithmeticException tooLarge) { throw failure("source ID namespace exhausted"); }
        }
    }

    private static void reject(Statement sql,String query,String label) throws SQLException {
        if (number(sql,query)!=0) throw failure(label);
    }

    private static SQLException failure(String label) {
        return new SQLException("V54 issue merge refused: "+label+"; stop writers and verify or restore the V53 backup before retrying");
    }
}
