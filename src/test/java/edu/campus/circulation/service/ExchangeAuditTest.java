package edu.campus.circulation.service;

import edu.campus.circulation.repository.DemoDatabase;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static edu.campus.circulation.service.DemoService.Action.*;
import static edu.campus.circulation.service.DemoService.Profile.*;
import static org.junit.jupiter.api.Assertions.*;

class ExchangeAuditTest {
    @TempDir Path directory;

    @Test
    void auditRecordsCommittedChangesIncludingAutomaticRejection() throws Exception {
        var database = DemoDatabase.open(directory.resolve("audit.db"));
        var service = new DemoService(database);
        long item = service.market("多件演示", null).get(0).id();
        var other = service.profiles().stream().filter(p -> p.label().equals("王同学")).findFirst().orElseThrow();
        long winner = service.request(CHEN, item, "申请全部", 5);
        long loser = service.request(other, item, "想要一件", 1);
        assertThrows(IllegalArgumentException.class, () -> service.transition(CHEN, winner, ACCEPT));
        service.transition(LIN, winner, ACCEPT);
        service.transition(LIN, winner, COMPLETE);
        var events = database.executeWithConnection(connection -> {
            var rows = new ArrayList<String>();
            try (var query = connection.prepareStatement("""
                    SELECT action, current_status, quantity, actor_id
                    FROM exchange_audit_log WHERE exchange_id IN (?, ?) ORDER BY id
                    """)) {
                query.setLong(1, winner);
                query.setLong(2, loser);
                try (var result = query.executeQuery()) {
                    while (result.next()) rows.add(result.getString(1) + "/" + result.getString(2)
                            + "/" + result.getInt(3) + "/" + result.getLong(4));
                }
            }
            return rows;
        });
        assertEquals(List.of("REQUEST/PENDING/5/" + CHEN.id(), "REQUEST/PENDING/1/" + other.id(),
                "ACCEPT/ACCEPTED/5/" + LIN.id(), "AUTO_REJECT/REJECTED/1/" + LIN.id(),
                "COMPLETE/COMPLETED/5/" + LIN.id()), events);
    }
}
