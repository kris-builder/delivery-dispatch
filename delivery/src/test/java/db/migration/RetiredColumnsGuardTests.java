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

class RetiredColumnsGuardTests {
    @Test
    void nonemptyLastColumnStopsEveryDdlAndReportsOnlyNames() throws Exception {
        var context = mock(Context.class);
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            ResultSet row = mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(call.getArgument(0, String.class).contains("auto_operation_id"));
            return row;
        });

        var migration = new V44__Drop_retired_columns();
        var error = assertThrows(SQLException.class, () -> migration.migrate(context));
        assertTrue(error.getMessage().contains("parcel_authorization.auto_operation_id"));
        assertTrue(error.getMessage().contains("No V44 DDL executed"));
        verify(statement, times(8)).executeQuery(anyString());
        verify(statement, never()).execute(anyString());
    }

    @Test
    void allColumnGuardsPrecedeAnyDdlAndNewConstraintRetainsHistoricalKind() throws Exception {
        var context = mock(Context.class);
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            ResultSet row = mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(false);
            return row;
        });

        var migration = new V44__Drop_retired_columns();
        assertFalse(migration.canExecuteInTransaction());
        assertEquals(migration.getChecksum(), new V44__Drop_retired_columns().getChecksum());
        migration.migrate(context);
        var order = inOrder(statement);
        order.verify(statement, times(8)).executeQuery(anyString());
        order.verify(statement).execute(contains("DROP COLUMN grid_code"));
        order.verify(statement).execute(contains("DROP COLUMN longitude"));
        order.verify(statement).execute(contains("DROP COLUMN trip_parcel_id"));
        order.verify(statement).execute(contains("status IN ('USED', 'REVOKED')"));
        order.verify(statement).close();
        verify(statement, times(4)).execute(anyString());
    }
}
