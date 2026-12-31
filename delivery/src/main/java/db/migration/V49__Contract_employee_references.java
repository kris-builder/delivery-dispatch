package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Writers MUST be stopped before V48 and until V49 and the matching application
 * are deployed. MySQL DDL is not transactional: verify a pre-V48 backup first,
 * restore on partial failure, never repair and rerun over half-contracted data.
 */
public class V49__Contract_employee_references extends BaseJavaMigration {
    private record Ref(String table, String oldColumn, String column, boolean worker, boolean required,
                       String scopeJoins, String scope, String fkScope, String oldFkScope) {
        String oldTable() { return worker ? "worker_profile" : "employee_account"; }
        String mapping() { return worker ? "legacy_worker_id" : "legacy_account_id"; }
        boolean shadow() { return !oldColumn.equals(column); }
    }
    private static final String PARCEL = " LEFT JOIN parcel p ON p.id=r.parcel_id";
    private static final String EVENT_PARCEL = " LEFT JOIN parcel_event ev ON ev.id=r.event_id LEFT JOIN parcel p ON p.id=ev.parcel_id";
    private static final String QUARANTINE_NETWORK = " LEFT JOIN inbound_batch b ON b.id=r.batch_id";
    private static final String REVIEW_NETWORK = " LEFT JOIN inbound_quarantine q ON q.id=r.quarantine_id LEFT JOIN inbound_batch b ON b.id=q.batch_id";
    private static final String UNIT_NETWORK = " LEFT JOIN org_unit u ON u.id=r.unit_id";
    private static final String EXCEPTION_NETWORK = " LEFT JOIN parcel_exception x ON x.id=r.exception_id";
    private static final String TRANSFER_NETWORK = " LEFT JOIN transfer_batch b ON b.id=r.batch_id";
    // 27 external identity FKs. Validate original business network, not login/employment status.
    private static final List<Ref> REFS = List.of(
        new Ref("delivery_area","fixed_worker_id","fixed_employee_id",true,false,"","r.network_id","network_id","network_id"),
        w("parcel","holder_worker_id","holder_employee_id",false,"","r.network_id","network_id"),
        w("parcel","assigned_worker_id","assigned_employee_id",false,"","r.network_id","network_id"),
        w("parcel_authorization","authorized_worker_id","authorized_employee_id",false,PARCEL,"p.network_id",null),
        w("custody_handover","from_worker_id","from_employee_id",false,EVENT_PARCEL,"p.network_id",null),
        w("custody_handover","to_worker_id","to_employee_id",false,EVENT_PARCEL,"p.network_id",null),
        w("parcel_exception","responsible_worker_id","responsible_employee_id",false,"","r.network_id","network_id"),
        w("settlement_ledger","account_id","beneficiary_employee_id",true,"","r.network_id","network_id"),
        w("settlement_reconcile_diff","account_id","beneficiary_employee_id",true,"","r.network_id","network_id"),
        w("courier_leave","worker_id","employee_id",true,UNIT_NETWORK,"COALESCE(u.parent_id,u.id)","unit_id"),
        w("area_substitute","worker_id","employee_id",true,UNIT_NETWORK,"COALESCE(u.parent_id,u.id)","unit_id"),
        a("area_rule","updated_by",true,"","r.network_id","network_id"),
        a("inbound_batch","imported_by",true,"","r.network_id","network_id"),
        a("parcel_event","actor_employee_id",false,PARCEL,"p.network_id",null),
        a("inbound_receipt","received_by",true,PARCEL,"p.network_id",null),
        a("sort_credit","employee_id",true,UNIT_NETWORK,"COALESCE(u.parent_id,u.id)",null),
        a("inbound_quarantine","reported_by",true,QUARANTINE_NETWORK,"b.network_id",null),
        a("inbound_quarantine_review","reviewed_by",true,REVIEW_NETWORK,"b.network_id",null),
        a("delivery_agreement","confirmed_by",false,PARCEL,"p.network_id",null),
        a("parcel_exception","handler_id",false,"","r.network_id","network_id"),
        a("transfer_batch","published_by",true,"","r.network_id","network_id"),
        a("transfer_check","checked_by",true,TRANSFER_NETWORK,"b.network_id",null),
        a("exception_action","actor_id",false,EXCEPTION_NETWORK,"x.network_id",null),
        a("delivery_proof","uploaded_by",true,"","r.network_id","network_id"),
        a("courier_leave","created_by",false,UNIT_NETWORK,"COALESCE(u.parent_id,u.id)",null),
        a("area_substitute","created_by",false,UNIT_NETWORK,"COALESCE(u.parent_id,u.id)",null),
        new Ref("settlement_ledger","operator_account_id","operator_employee_id",false,false,
                "","r.network_id","network_id",null)
    );
    private static Ref w(String t,String old,String col,boolean required,String joins,String scope,String fkScope) {
        return new Ref(t,old,col,true,required,joins,scope,fkScope,null);
    }
    private static Ref a(String t,String col,boolean required,String joins,String scope,String fkScope) {
        return new Ref(t,col,col,false,required,joins,scope,fkScope,null);
    }

    private static final List<String> GUARDS = List.of(
        // Verify full V48 mapping again in case an old writer changed the source.
        """
        SELECT EXISTS(SELECT 1 FROM employee_account a LEFT JOIN employee e ON e.legacy_account_id=a.id
            LEFT JOIN org_unit u ON u.id=a.unit_id
            WHERE e.id IS NULL OR NOT (e.id=a.id AND e.unit_id=a.unit_id
                AND e.network_id=COALESCE(u.parent_id,u.id) AND BINARY e.role_code=BINARY a.role_code
                AND e.legacy_worker_id<=>a.worker_id AND BINARY e.login_name<=>BINARY a.login_name
                AND BINARY e.password_hash<=>BINARY a.password_hash AND BINARY e.login_status=BINARY a.status
                AND e.must_change_password<=>a.must_change_password AND e.session_version<=>a.session_version
                AND (a.worker_id IS NOT NULL OR (e.employee_no IS NULL
                    AND e.display_name IS NULL AND e.employment_active IS NULL))))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM worker_profile w LEFT JOIN employee e ON e.legacy_worker_id=w.id
            LEFT JOIN employee_account a ON a.worker_id=w.id LEFT JOIN org_unit u ON u.id=w.unit_id
            WHERE e.id IS NULL OR NOT (e.unit_id=w.unit_id AND e.network_id=COALESCE(u.parent_id,u.id)
                AND BINARY e.employee_no<=>BINARY w.worker_no AND BINARY e.display_name<=>BINARY w.display_name
                AND e.employment_active<=>w.active AND BINARY e.legacy_worker_kind<=>BINARY w.kind
                AND e.legacy_account_id<=>a.id AND (a.id IS NOT NULL OR e.login_status='NO_LOGIN')))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM employee e LEFT JOIN employee_account a ON a.id=e.legacy_account_id
            LEFT JOIN worker_profile w ON w.id=e.legacy_worker_id
            WHERE (e.legacy_account_id IS NULL AND e.legacy_worker_id IS NULL)
               OR (e.legacy_account_id IS NOT NULL AND a.id IS NULL)
               OR (e.legacy_worker_id IS NOT NULL AND w.id IS NULL))
        """,
        """
        SELECT EXISTS(SELECT 1 FROM employee e JOIN org_unit u ON u.id=e.unit_id
            LEFT JOIN org_unit n ON n.id=e.network_id
            WHERE n.id IS NULL OR n.kind<>'NETWORK' OR n.parent_id IS NOT NULL OR
                NOT (e.network_id<=>COALESCE(u.parent_id,u.id)) OR
                (u.kind='NETWORK' AND u.parent_id IS NOT NULL) OR
                (u.kind='PICKUP_STATION' AND u.parent_id IS NULL))
        """,
        // EMPLOYEE is an old account ID; WEBHOOK is a network ID. Never remap
        // webhook IDs by numeric coincidence with employee or worker IDs.
        """
        SELECT EXISTS(SELECT 1 FROM operation_receipt o
            LEFT JOIN employee e ON e.legacy_account_id=o.actor_id AND BINARY o.actor_type='EMPLOYEE'
            LEFT JOIN org_unit n ON n.id=o.actor_id AND BINARY o.actor_type='WEBHOOK'
            WHERE (BINARY o.actor_type='EMPLOYEE' AND (e.id IS NULL OR e.id<>o.actor_id))
               OR (BINARY o.actor_type='WEBHOOK' AND (n.id IS NULL OR n.kind<>'NETWORK' OR n.parent_id IS NOT NULL))
               OR BINARY o.actor_type NOT IN ('EMPLOYEE','WEBHOOK'))
        """
    );
    private static final String FK_CATALOG = """
        SELECT table_name,constraint_name,column_name,referenced_table_name,referenced_column_name
        FROM information_schema.key_column_usage
        WHERE table_schema=DATABASE() AND referenced_table_schema=DATABASE()
          AND referenced_table_name IN ('employee_account','worker_profile')
        ORDER BY table_name,constraint_name,ordinal_position
        """;
    private record Key(String table,String name,String target,List<String> columns,List<String> targetColumns) {}
    private record IndexPart(String column,String direction,boolean supported) {}
    private record Index(String table,String name,boolean unique,boolean visible,List<IndexPart> parts) {}
    private static final String INDEX_CATALOG = """
        SELECT table_name,index_name,non_unique,is_visible,column_name,collation,
               sub_part,index_type,expression
        FROM information_schema.statistics WHERE table_schema=DATABASE()
        ORDER BY table_name,index_name,seq_in_index
        """;
    private static final String FIXED_CHECK = """
        ADD CONSTRAINT ck_area_fixed_employee_pair CHECK (
            (fixed_employee_id IS NULL)=(fixed_owner_updated_at IS NULL))
        """;

    @Override public boolean canExecuteInTransaction() { return false; }
    @Override public Integer getChecksum() {
        var crc=new CRC32();
        crc.update((REFS.toString()+GUARDS+FK_CATALOG+INDEX_CATALOG+FIXED_CHECK+"contract-v1").getBytes(StandardCharsets.UTF_8));
        return (int)crc.getValue();
    }

    @Override public void migrate(Context context) throws SQLException {
        try(var s=context.getConnection().createStatement()) {
            for (int i=0;i<GUARDS.size();i++) block(s,GUARDS.get(i),"identity/actor guard "+(i+1));
            var keys=readKeys(s);
            var expected=new LinkedHashMap<Ref,Key>();
            for (var ref:REFS) {
                var columns=ref.oldFkScope==null?List.of(ref.oldColumn):List.of(ref.oldFkScope,ref.oldColumn);
                var targets=ref.oldFkScope==null?List.of("id"):List.of("unit_id","id");
                var matches=keys.stream().filter(k->k.table.equals(ref.table)&&k.target.equals(ref.oldTable())
                        && k.columns.equals(columns)&&k.targetColumns.equals(targets)).toList();
                if(matches.size()!=1) fail("unexpected source FK "+ref.table+"."+ref.oldColumn);
                expected.put(ref,matches.getFirst());
                guardRef(s,ref);
                if (ref.shadow()) block(s,"SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='"+ref.table+"' AND column_name='"+ref.column+"')","partial target column "+ref.table+"."+ref.column);
            }
            var internal=keys.stream().filter(k->k.table.equals("employee_account")&&k.target.equals("worker_profile")
                    &&k.columns.equals(List.of("worker_id"))&&k.targetColumns.equals(List.of("id"))).count();
            if(internal!=1 || keys.size()!=REFS.size()+1) fail("unrecognized incoming identity FK");
            var indexes=affectedIndexes(s);
            // No destructive DDL until ALL old/shadow references are verified.
            // Only identity columns are written. JSON/hash/business keys stay intact.
            s.execute("ALTER TABLE employee ADD CONSTRAINT uq_employee_unit_id UNIQUE(unit_id,id)");
            for(var ref:REFS) if(ref.shadow()) {
                s.execute("ALTER TABLE "+ref.table+" ADD COLUMN "+ref.column+" BIGINT NULL");
                s.executeUpdate("UPDATE "+ref.table+" r JOIN employee e ON e."+ref.mapping()+"=r."+ref.oldColumn+
                        " SET r."+ref.column+"=e.id");
            }
            for(var ref:REFS) {
                block(s,"SELECT EXISTS(SELECT 1 FROM "+ref.table+" r LEFT JOIN employee e ON e."+ref.mapping()+"=r."+ref.oldColumn+
                        " WHERE NOT (r."+ref.column+" <=> e.id))","backfill mismatch "+ref.table+"."+ref.column);
            }
            // Prebuild replacement indexes so unaffected FKs sharing a prefix
            // never lose supporting indexes. Preserve uniqueness and column order.
            for(var index:indexes) s.execute("ALTER TABLE "+quote(index.table)+" ADD "+
                    (index.unique?"UNIQUE ":"")+"INDEX "+quote(tempName(index))+"("+indexColumns(index)+")"+
                    (index.visible?"":" INVISIBLE"));
            var byTable=new LinkedHashMap<String,List<Ref>>();
            for(var ref:REFS) byTable.computeIfAbsent(ref.table,t->new ArrayList<>()).add(ref);
            for(var entry:byTable.entrySet()) {
                String t=entry.getKey();
                var ddl=new ArrayList<String>();
                for(var ref:entry.getValue()) ddl.add("DROP FOREIGN KEY "+quote(expected.get(ref).name));
                if(t.equals("delivery_area")) ddl.add("DROP CHECK ck_area_fixed_owner_pair");
                for(var index:indexes) if(index.table.equals(t)) ddl.add("DROP INDEX "+quote(index.name));
                for(var ref:entry.getValue()) if(ref.shadow()) {
                    ddl.add("DROP COLUMN "+quote(ref.oldColumn));
                    if(ref.required) ddl.add("MODIFY COLUMN "+quote(ref.column)+" BIGINT NOT NULL");
                }
                for(var ref:entry.getValue()) ddl.add(newFk(ref));
                if(t.equals("delivery_area")) ddl.add(FIXED_CHECK);
                s.execute("ALTER TABLE "+quote(t)+" "+String.join(", ",ddl));
                for(var index:indexes) if(index.table.equals(t)) s.execute("ALTER TABLE "+quote(t)+
                        " RENAME INDEX "+quote(tempName(index))+" TO "+quote(index.name));
            }
            var remaining=readKeys(s);
            if(remaining.size()!=1 || !remaining.getFirst().table.equals("employee_account")) fail("uncontracted identity references");
            block(s,"""
                SELECT (SELECT COUNT(DISTINCT CONCAT(table_name,':',constraint_name))
                    FROM information_schema.key_column_usage
                    WHERE table_schema=DATABASE() AND referenced_table_schema=DATABASE()
                      AND referenced_table_name='employee')<>27
                ""","employee FK inventory mismatch");
            s.execute("DROP TABLE employee_account,worker_profile");
        }
    }

    private static void guardRef(Statement s,Ref ref) throws SQLException {
        String conditions="e.id IS NULL OR "+ref.scope+" IS NULL OR NOT (e.network_id <=> "+ref.scope+")";
        if(!ref.worker) conditions+=" OR NOT (e.id <=> r."+ref.oldColumn+")";
        if("unit_id".equals(ref.fkScope)) conditions+=" OR NOT (e.unit_id <=> r.unit_id)";
        if(ref.table.equals("delivery_area")) conditions+=" OR e.role_code<>'NETWORK_COURIER'";
        block(s,"SELECT EXISTS(SELECT 1 FROM "+ref.table+" r"+ref.scopeJoins+
                " LEFT JOIN employee e ON e."+ref.mapping()+"=r."+ref.oldColumn+
                " WHERE (r."+ref.oldColumn+" IS NOT NULL AND ("+conditions+"))"+
                (ref.required?" OR r."+ref.oldColumn+" IS NULL":"")+")",
                "unmapped/cross-network "+ref.table+"."+ref.oldColumn);
    }
    private static String newFk(Ref r) {
        String local=r.fkScope==null?r.column:r.fkScope+","+r.column;
        String target=r.fkScope==null?"id":r.fkScope+",id";
        return "ADD CONSTRAINT "+quote("fk_v49_"+r.table+"_"+r.column)+" FOREIGN KEY("+local+
                ") REFERENCES employee("+target+")";
    }
    private static List<Key> readKeys(Statement s) throws SQLException {
        Map<String,Key> rows=new LinkedHashMap<>();
        try(var rs=s.executeQuery(FK_CATALOG)) {
            while(rs.next()) {
                String table=rs.getString(1), name=rs.getString(2), target=rs.getString(4);
                var key=rows.computeIfAbsent(table+"."+name, k->new Key(table,name,target,new ArrayList<>(),new ArrayList<>()));
                key.columns.add(rs.getString(3)); key.targetColumns.add(rs.getString(5));
            }
        }
        return List.copyOf(rows.values());
    }
    private static List<Index> affectedIndexes(Statement s) throws SQLException {
        Map<String,Index> rows=new LinkedHashMap<>();
        try(var rs=s.executeQuery(INDEX_CATALOG)) {
            while(rs.next()) {
                String table=rs.getString(1), name=rs.getString(2);
                boolean unique=!rs.getBoolean(3),visible="YES".equals(rs.getString(4));
                var index=rows.computeIfAbsent(table+"."+name,k->new Index(table,name,unique,visible,new ArrayList<>()));
                String column=rs.getString(5), direction=rs.getString(6);
                boolean supported=column!=null&&rs.getObject(7)==null&&"BTREE".equals(rs.getString(8))
                        &&rs.getString(9)==null&&("A".equals(direction)||"D".equals(direction));
                index.parts.add(new IndexPart(column,direction,supported));
            }
        }
        var affected=new ArrayList<Index>();
        for(var index:rows.values()) if(index.parts.stream().anyMatch(p->rename(index.table,p.column)!=null)) {
            if(index.name.equals("PRIMARY")||index.parts.stream().anyMatch(p->!p.supported)
                    ||index.name.length()>59||rows.containsKey(index.table+"."+tempName(index)))
                fail("unsupported identity index "+index.table+"."+index.name);
            affected.add(index);
        }
        return affected;
    }
    private static String rename(String table,String old) {
        return REFS.stream().filter(r->r.shadow()&&r.table.equals(table)&&r.oldColumn.equals(old))
                .map(Ref::column).findFirst().orElse(null);
    }
    private static String indexColumns(Index index) {
        return String.join(",",index.parts.stream().map(p->{
            String renamed=rename(index.table,p.column);
            return quote(renamed==null?p.column:renamed)+("D".equals(p.direction)?" DESC":" ASC");
        }).toList());
    }
    private static String tempName(Index index) { return "v49_"+index.name; }
    private static String quote(String identifier) { return "`"+identifier.replace("`","``")+"`"; }
    private static void block(Statement s,String query,String reason) throws SQLException {
        try(var rs=s.executeQuery(query)) {
            if(!rs.next()||rs.getBoolean(1)||rs.wasNull()) fail(reason);
        }
    }
    private static void fail(String reason) throws SQLException {
        throw new SQLException("V49 blocked: "+reason+"; stop writers, preserve verified pre-V48 backup; if DDL was applied restore before retry. Never guess identity mappings.");
    }
}
