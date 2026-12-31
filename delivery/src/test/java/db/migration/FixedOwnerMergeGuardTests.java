package db.migration;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

class FixedOwnerMergeGuardTests {
    private final Context context = mock(Context.class);
    private final Statement statement = mock(Statement.class);
    private final V46__Merge_area_fixed_owner migration = new V46__Merge_area_fixed_owner();

    @Test
    void stopsBeforeDdlIfLegacyMappingIsInvalid() throws Exception {
        results(false, true);
        var failure = assertThrows(SQLException.class, () -> migration.migrate(context));
        assertTrue(failure.getMessage().contains("cross-network"));
        verify(statement, never()).execute(anyString());
        verify(statement, never()).executeUpdate(anyString());
    }

    @Test
    void stopsBeforeDdlIfTargetShapeAlreadyExists() throws Exception {
        results(true);
        var failure = assertThrows(SQLException.class, () -> migration.migrate(context));
        assertTrue(failure.getMessage().contains("not a clean V45"));
        verify(statement, times(1)).executeQuery(anyString());
        verify(statement, never()).execute(anyString());
        verify(statement, never()).executeUpdate(anyString());
    }

    @Test
    void keepsSourceIfCopyDoesNotExactlyMatch() throws Exception {
        results(false, false, true);
        var failure = assertThrows(SQLException.class, () -> migration.migrate(context));
        assertTrue(failure.getMessage().contains("area_duty was not dropped"));
        verify(statement).executeUpdate(contains("a.fixed_owner_updated_at=d.updated_at"));
        verify(statement, never()).execute(contains("DROP TABLE"));
    }

    @Test
    void copiesAndVerifiesBothDirectionsBeforeRetiringSource() throws Exception {
        results(false, false, false);
        assertFalse(migration.canExecuteInTransaction());
        assertEquals(migration.getChecksum(), new V46__Merge_area_fixed_owner().getChecksum());
        migration.migrate(context);
        var order = inOrder(statement);
        order.verify(statement).executeQuery(contains("information_schema.columns"));
        order.verify(statement).executeQuery(contains("w.unit_id<>a.network_id"));
        order.verify(statement).execute(contains("UNIQUE (unit_id,id)"));
        order.verify(statement).execute(contains("FOREIGN KEY (network_id,fixed_worker_id)"));
        order.verify(statement).executeUpdate(contains("a.fixed_owner_updated_at=d.updated_at"));
        order.verify(statement).executeQuery(contains("d.area_id IS NULL"));
        order.verify(statement).execute("DROP TABLE area_duty");
    }

    private void results(boolean... values) throws SQLException {
        var connection = mock(Connection.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        var i = new java.util.concurrent.atomic.AtomicInteger();
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            var row = mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(values[i.getAndIncrement()]);
            return row;
        });
    }
}
