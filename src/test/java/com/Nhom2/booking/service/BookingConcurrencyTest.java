package com.Nhom2.booking.service;

import com.Nhom2.booking.dto.BookingRequest;
import com.Nhom2.booking.dto.BookingRoomRequest;
import com.Nhom2.booking.entity.Hotel;
import com.Nhom2.booking.entity.Room;
import com.Nhom2.booking.entity.User;
import com.Nhom2.booking.enums.UserRole;
import com.Nhom2.booking.exception.BusinessException;
import com.Nhom2.booking.repository.HotelRepository;
import com.Nhom2.booking.repository.RoomRepository;
import com.Nhom2.booking.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs against the real PostgreSQL of the test run (the postgres service in CI): the double-booking guard is a row
 * lock ({@code SELECT ... FOR UPDATE}), which the mock-based {@link BookingServiceTest} cannot exercise.
 */
@SpringBootTest
class BookingConcurrencyTest {

    private static final int GUESTS = 8;

    @Autowired
    private BookingService bookingService;
    @Autowired
    private HotelRepository hotelRepository;
    @Autowired
    private RoomRepository roomRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JdbcTemplate jdbc;

    private Hotel hotel;
    private Room room;
    private User guest;

    @BeforeEach
    void createHotelWithOneRoomLeft() {
        // The test writes rows, so it must never run against a real database (the default URL is production).
        String database = jdbc.queryForObject("select current_database()", String.class);
        assumeTrue(database != null && database.contains("test"),
                "Skipped: database '" + database + "' is not a test database");

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        hotel = new Hotel();
        hotel.setName("Concurrency test hotel " + suffix);
        hotel.setCity("Hà Nội");
        hotel.setStatus("ACTIVE");
        hotel = hotelRepository.save(hotel);

        room = new Room();
        room.setName("Last room");
        room.setType("STANDARD");
        room.setPricePerNight(1_000_000.0);
        room.setCapacity(2);
        room.setQuantity(1);
        room.setHotel(hotel);
        room = roomRepository.save(room);

        guest = new User();
        guest.setUsername("concurrency-" + suffix);
        guest.setEmail("concurrency-" + suffix + "@example.test");
        guest.setPassword("not-a-real-password-hash");
        guest.setRole(UserRole.USER);
        guest = userRepository.save(guest);
    }

    @AfterEach
    void deleteTestRows() {
        if (hotel == null) {
            return;
        }
        jdbc.update("delete from booking_rooms where room_id = ?", room.getId());
        jdbc.update("delete from bookings where hotel_id = ?", hotel.getId());
        jdbc.update("delete from rooms where id = ?", room.getId());
        jdbc.update("delete from hotels where id = ?", hotel.getId());
        jdbc.update("delete from users where id = ?", guest.getId());
    }

    @Test
    void simultaneousRequestsCannotBookTheLastRoomTwice() throws Exception {
        BookingRequest request = bookingForOneNight(LocalDate.now().plusDays(30));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(GUESTS);
        List<Future<String>> outcomes = new ArrayList<>();
        try {
            Callable<String> attempt = () -> {
                start.await();
                try {
                    bookingService.createBooking(guest.getUsername(), hotel.getId(), request);
                    return "booked";
                } catch (BusinessException e) {
                    return e.getCode();
                }
            };
            for (int i = 0; i < GUESTS; i++) {
                outcomes.add(pool.submit(attempt));
            }
            start.countDown();

            List<String> results = new ArrayList<>();
            for (Future<String> outcome : outcomes) {
                results.add(outcome.get(60, TimeUnit.SECONDS));
            }

            assertThat(results).containsOnlyOnce("booked");
            assertThat(results).filteredOn(r -> !r.equals("booked"))
                    .hasSize(GUESTS - 1)
                    .containsOnly("error.booking.roomUnavailable");
        } finally {
            pool.shutdownNow();
        }

        Integer reserved = jdbc.queryForObject(
                "select coalesce(sum(br.quantity), 0) from booking_rooms br where br.room_id = ?",
                Integer.class, room.getId());
        assertThat(reserved).isEqualTo(1);
    }

    private BookingRequest bookingForOneNight(LocalDate checkIn) {
        BookingRoomRequest lastRoom = new BookingRoomRequest();
        lastRoom.setRoomId(room.getId());
        lastRoom.setQuantity(1);

        BookingRequest request = new BookingRequest();
        request.setCheckInDate(checkIn);
        request.setCheckOutDate(checkIn.plusDays(1));
        request.setRooms(List.of(lastRoom));
        return request;
    }
}
