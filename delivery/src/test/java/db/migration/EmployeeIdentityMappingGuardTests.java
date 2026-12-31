package db.migration;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

class EmployeeIdentityMappingGuardTests {
    @Test
    void malformedExplicitBindingFailsBeforeAnyPermanentWrite() throws Exception {
        var context=mock(Context.class);
        var connection=mock(Connection.class);
        var statement=mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            var row=mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(call.getArgument(0,String.class).contains("a.unit_id<>w.unit_id"));
            return row;
        });

        var failure=assertThrows(SQLException.class, () -> new V48__Create_employee_identity_mapping().migrate(context));
        assertEquals("V48 blocked before DDL: account role, unit, network or explicit profile binding mismatch",
                failure.getMessage());
        verify(statement,never()).execute(anyString());
        verify(statement,never()).executeUpdate(anyString());
        verify(connection,never()).prepareStatement(anyString());
    }

    @Test
    void exhaustedIdentitySpaceFailsBeforeAnyPermanentWrite() throws Exception {
        var context=mock(Context.class);
        var connection=mock(Connection.class);
        var statement=mock(Statement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            var row=mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(false);
            when(row.getLong(1)).thenReturn(Long.MAX_VALUE-1);
            when(row.getLong(2)).thenReturn(1L);
            return row;
        });

        var failure=assertThrows(SQLException.class, () -> new V48__Create_employee_identity_mapping().migrate(context));
        assertEquals("V48 blocked before DDL: legacy identity space exhausted",failure.getMessage());
        verify(statement,never()).execute(anyString());
        verify(statement,never()).executeUpdate(anyString());
        verify(connection,never()).prepareStatement(anyString());
    }

    @Test
    void createsOnlyEmployeeAfterPreflightAndAllocatesFromBothIdDomains() throws Exception {
        var context=mock(Context.class);
        var connection=mock(Connection.class);
        var statement=mock(Statement.class);
        var prepared=mock(PreparedStatement.class);
        when(context.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);
        when(statement.executeQuery(anyString())).thenAnswer(call -> {
            var row=mock(ResultSet.class);
            when(row.next()).thenReturn(true);
            when(row.getBoolean(1)).thenReturn(false);
            when(row.getLong(1)).thenReturn(100L);
            when(row.getLong(2)).thenReturn(2L);
            return row;
        });

        var migration=new V48__Create_employee_identity_mapping();
        assertEquals(migration.getChecksum(), new V48__Create_employee_identity_mapping().getChecksum());
        assertFalse(migration.canExecuteInTransaction());
        migration.migrate(context);
        var sequence=inOrder(statement,connection,prepared);
        sequence.verify(statement,times(6)).executeQuery(anyString());
        sequence.verify(statement).execute(contains("CREATE TABLE employee"));
        sequence.verify(statement).executeUpdate(contains("LEFT JOIN worker_profile w ON w.id=a.worker_id"));
        sequence.verify(connection).prepareStatement(contains("ROW_NUMBER() OVER (ORDER BY w.id)"));
        sequence.verify(prepared).setBigDecimal(1,BigDecimal.valueOf(100));
        sequence.verify(prepared).executeUpdate();
        sequence.verify(statement,times(5)).executeQuery(anyString());
        sequence.verify(statement).execute("ALTER TABLE employee AUTO_INCREMENT=103");
        verify(statement,times(2)).execute(anyString());
        verify(statement,times(1)).executeUpdate(anyString());
    }
}
