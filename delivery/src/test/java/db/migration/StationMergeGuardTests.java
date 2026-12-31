package db.migration;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StationMergeGuardTests {
    @Test
    void lastWeakReferenceStopsAllDdlAndCopy() throws Exception {
        var context = mock(Context.class);
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            ResultSet row = mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(call.getArgument(0,String.class).contains("pt.id=r.to_point_id"));
            return row;
        });
        var failure = assertThrows(SQLException.class, () -> new V47__Merge_station_pickup_point().migrate(context));
        assertTrue(failure.getMessage().contains("custody_handover.to_point_id"));
        verify(statement, times(11)).executeQuery(anyString());
        verify(statement, never()).execute(anyString());
        verify(statement, never()).executeUpdate(anyString());
    }

    @Test
    void completePreflightPrecedesAnyDdlAndSourceDropIsLast() throws Exception {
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
        var migration = new V47__Merge_station_pickup_point();
        assertFalse(migration.canExecuteInTransaction());
        assertEquals(migration.getChecksum(), new V47__Merge_station_pickup_point().getChecksum());
        migration.migrate(context);
        var order = inOrder(statement);
        order.verify(statement, times(11)).executeQuery(anyString());
        order.verify(statement).execute(contains("ALTER TABLE org_unit"));
        order.verify(statement).executeUpdate(contains("UPDATE org_unit s JOIN pickup_point"));
        order.verify(statement).execute("DROP TABLE pickup_point");
        order.verify(statement).close();
        verify(statement,times(13)).execute(anyString());
    }
}
