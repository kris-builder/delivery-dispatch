package db.migration;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class EmployeeReferenceContractGuardTests {
    @ParameterizedTest
    @ValueSource(strings={"BINARY e.password_hash","BINARY o.actor_type NOT IN"})
    void staleIdentityOrUnknownActorBlocksBeforeAnyWrites(String badQuery) throws Exception {
        var context=mock(Context.class);
        var connection=mock(Connection.class);
        var statement=mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            var row=mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(call.getArgument(0,String.class).contains(badQuery));
            return row;
        });
        var failure=assertThrows(SQLException.class,()->new V49__Contract_employee_references().migrate(context));
        assertTrue(failure.getMessage().contains("V49 blocked: identity/actor guard"));
        verify(statement,never()).execute(anyString());
        verify(statement,never()).executeUpdate(anyString());
    }

    @Test
    void missingExpectedLegacyFkBlocksBeforeAnyWrites() throws Exception {
        var context=mock(Context.class);
        var connection=mock(Connection.class);
        var statement=mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            var row=mock(ResultSet.class);
            when(row.next()).thenReturn(!call.getArgument(0,String.class).contains("information_schema.key_column_usage"));
            return row;
        });
        var migration=new V49__Contract_employee_references();
        assertEquals(migration.getChecksum(),new V49__Contract_employee_references().getChecksum());
        assertFalse(migration.canExecuteInTransaction());
        var failure=assertThrows(SQLException.class,()->migration.migrate(context));
        assertTrue(failure.getMessage().contains("unexpected source FK delivery_area.fixed_worker_id"));
        verify(statement,never()).execute(anyString());
        verify(statement,never()).executeUpdate(anyString());
    }
}
