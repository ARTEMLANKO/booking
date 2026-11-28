package org.example;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class Bookings {
    static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final String VIEW_QUERY = """
            SELECT b.id, b.slot_start, b.cancelled_at IS NOT NULL AS cancelled,
                   r.id AS room_id, r.name, r.building, r.capacity
            FROM booking b JOIN room r ON r.id = b.room_id
            """;
    private final JdbcClient db;

    Bookings(JdbcClient db) {
        this.db = db;
    }

    List<Room> rooms() {
        return db.sql("SELECT id AS room_id, name, building, capacity FROM room ORDER BY name, building, id")
                .query((rs, row) -> readRoom(rs)).list();
    }

    Schedule schedule(long userId, long roomId, LocalDate date) {
        LocalDateTime now = LocalDateTime.now(MOSCOW);
        validateDate(date, now.toLocalDate());
        Room room = room(roomId);
        if (date.getDayOfWeek().getValue() > 5) {
            return new Schedule(room, date, List.of());
        }
        Map<LocalDateTime, Long> owners = new java.util.HashMap<>();
        db.sql("""
                SELECT slot_start, user_id FROM booking
                WHERE room_id = ? AND cancelled_at IS NULL
                    AND slot_start >= ? AND slot_start < ?
                """).params(roomId, date.atStartOfDay(), date.plusDays(1).atStartOfDay())
                .query((rs, row) -> Map.entry(rs.getObject(1, LocalDateTime.class), rs.getLong(2)))
                .list().forEach(entry -> owners.put(entry.getKey(), entry.getValue()));
        List<Slot> slots = new ArrayList<>();
        for (int hour = 9; hour <= 17; hour++) {
            var start = date.atTime(hour, 0);
            Long owner = owners.get(start);
            SlotState state;
            if (owner != null) {
                state = owner == userId ? SlotState.MINE : SlotState.BUSY;
            } else {
                state = start.isAfter(now) ? SlotState.FREE : SlotState.UNAVAILABLE;
            }
            slots.add(new Slot(start, start.plusHours(1), state));
        }
        return new Schedule(room, date, slots);
    }

    List<Booking> mine(long userId) {
        LocalDateTime now = LocalDateTime.now(MOSCOW);
        return db.sql(VIEW_QUERY + " WHERE b.user_id = ? ORDER BY b.slot_start, b.id")
                .param(userId)
                .query((rs, row) -> view(rs.getLong("id"), readRoom(rs),
                        rs.getObject("slot_start", LocalDateTime.class), rs.getBoolean("cancelled"), now)).list();
    }

    Booking create(long userId, Long roomId, LocalDateTime slotStart) {
        if (roomId == null || slotStart == null) {
            throw invalidSlot();
        }
        LocalDateTime now = LocalDateTime.now(MOSCOW);
        validateDate(slotStart.toLocalDate(), now.toLocalDate());
        if (slotStart.getDayOfWeek().getValue() > 5 || slotStart.getHour() < 9
                || slotStart.getHour() > 17 || !slotStart.equals(slotStart.truncatedTo(ChronoUnit.HOURS))
                || !slotStart.isAfter(now)) {
            throw invalidSlot();
        }
        Room room = room(roomId);
        try {
            long id = db.sql("""
                    INSERT INTO booking (user_id, room_id, slot_start)
                    SELECT ?, ?, ?
                    WHERE ? > (clock_timestamp() AT TIME ZONE 'Europe/Moscow')
                    RETURNING id
                    """).params(userId, roomId, slotStart, slotStart)
                    .query(Long.class).optional().orElseThrow(Bookings::invalidSlot);
            return view(id, room, slotStart, false, LocalDateTime.now(MOSCOW));
        } catch (DuplicateKeyException ex) {
            if (ex.getMostSpecificCause() instanceof PSQLException pg && pg.getServerErrorMessage() != null
                    && "23505".equals(pg.getSQLState())) {
                String index = pg.getServerErrorMessage().getConstraint();
                if ("uq_booking_room_slot".equals(index)) {
                    throw new Failure(HttpStatus.CONFLICT, "ROOM_SLOT_TAKEN", "Этот интервал уже занят.");
                }
                if ("uq_booking_user_slot".equals(index)) {
                    throw new Failure(HttpStatus.CONFLICT, "USER_SLOT_TAKEN", "У вас уже есть бронь на это время.");
                }
            }
            throw ex;
        }
    }

    Booking cancel(long userId, long id) {
        Booking existing = db.sql(VIEW_QUERY + " WHERE b.id = ? AND b.user_id = ?")
                .params(id, userId)
                .query((rs, row) -> view(id, readRoom(rs), rs.getObject("slot_start", LocalDateTime.class),
                        rs.getBoolean("cancelled"), LocalDateTime.now(MOSCOW)))
                .optional().orElseThrow(() -> new Failure(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND",
                        "Бронирование не найдено."));
        int changed = db.sql("""
                UPDATE booking SET cancelled_at = clock_timestamp()
                WHERE id = ? AND user_id = ? AND cancelled_at IS NULL
                  AND slot_start > (clock_timestamp() AT TIME ZONE 'Europe/Moscow')
                """).params(id, userId).update();
        if (changed == 0) {
            throw new Failure(HttpStatus.CONFLICT, "CANNOT_CANCEL",
                    "Бронь уже отменена или интервал начался.");
        }
        return view(id, existing.room(), existing.slotStart(), true, LocalDateTime.now(MOSCOW));
    }

    private Room room(long id) {
        return db.sql("SELECT id AS room_id, name, building, capacity FROM room WHERE id = ?")
                .param(id).query((rs, row) -> readRoom(rs)).optional()
                .orElseThrow(() -> new Failure(HttpStatus.NOT_FOUND, "ROOM_NOT_FOUND", "Переговорная не найдена."));
    }

    private static Room readRoom(ResultSet rs) throws SQLException {
        return new Room(rs.getLong("room_id"), rs.getString("name"), rs.getString("building"),
                rs.getInt("capacity"));
    }

    private static Booking view(long id, Room room, LocalDateTime start, boolean cancelled, LocalDateTime now) {
        var end = start.plusHours(1);
        var state = cancelled ? BookingState.CANCELLED
                : end.isAfter(now) ? BookingState.ACTIVE : BookingState.COMPLETED;
        return new Booking(id, room, start, end, state, !cancelled && start.isAfter(now));
    }

    private static void validateDate(LocalDate date, LocalDate today) {
        if (date.isBefore(today) || date.isAfter(today.plusDays(13))) {
            throw new Failure(HttpStatus.BAD_REQUEST, "DATE_OUT_OF_RANGE", "Выберите дату в пределах 14 дней.");
        }
    }

    private static Failure invalidSlot() {
        return new Failure(HttpStatus.BAD_REQUEST, "INVALID_SLOT", "Этот интервал недоступен для бронирования.");
    }

    record Room(long id, String name, String building, int capacity) {}
    record Schedule(Room room, LocalDate date, List<Slot> slots) {}
    record Slot(LocalDateTime slotStart, LocalDateTime slotEnd, SlotState state) {}
    record Booking(long id, Room room, LocalDateTime slotStart, LocalDateTime slotEnd,
                   BookingState status, boolean canCancel) {}
    enum SlotState { FREE, BUSY, MINE, UNAVAILABLE }
    enum BookingState { ACTIVE, CANCELLED, COMPLETED }

    static final class Failure extends RuntimeException {
        final HttpStatus status;
        final String code;

        Failure(HttpStatus status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
