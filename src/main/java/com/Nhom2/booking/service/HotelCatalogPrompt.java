package com.Nhom2.booking.service;

import com.Nhom2.booking.entity.Hotel;
import com.Nhom2.booking.entity.Room;

import java.text.NumberFormat;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/**
 * Describes the hotels and room prices to the AI assistant. Built from the database on every chat request so the
 * assistant never quotes a hotel or price that admins have since changed.
 */
public final class HotelCatalogPrompt {

    private static final Locale VIETNAMESE = Locale.forLanguageTag("vi-VN");
    private static final Comparator<Room> BY_PRICE_THEN_NAME = Comparator
            .comparing(Room::getPricePerNight)
            .thenComparing(Room::getName, Comparator.nullsLast(Comparator.naturalOrder()));

    private HotelCatalogPrompt() {
    }

    public static String describe(List<Hotel> hotels) {
        if (hotels.isEmpty()) {
            return "Hiện chưa có khách sạn nào trong hệ thống.";
        }

        StringJoiner catalog = new StringJoiner("\n");
        for (int i = 0; i < hotels.size(); i++) {
            Hotel hotel = hotels.get(i);
            catalog.add((i + 1) + ". " + hotel.getName() + location(hotel) + ": " + rooms(hotel));
        }

        List<Room> bookable = hotels.stream().flatMap(hotel -> bookableRooms(hotel).stream()).toList();
        if (!bookable.isEmpty()) {
            catalog.add("");
            catalog.add("PHÒNG RẺ NHẤT: " + roomAt(bookable.stream().min(BY_PRICE_THEN_NAME).orElseThrow()));
            catalog.add("PHÒNG ĐẮT NHẤT: " + roomAt(bookable.stream().max(BY_PRICE_THEN_NAME).orElseThrow()));
        }

        Set<String> cities = hotels.stream()
                .map(Hotel::getCity)
                .filter(city -> city != null && !city.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!cities.isEmpty()) {
            catalog.add("THÀNH PHỐ CÓ KHÁCH SẠN: " + String.join(", ", cities));
        }
        return catalog.toString();
    }

    /** " (city, rating★)", or nothing when neither is known. */
    private static String location(Hotel hotel) {
        StringJoiner location = new StringJoiner(", ", " (", ")").setEmptyValue("");
        if (hotel.getCity() != null && !hotel.getCity().isBlank()) {
            location.add(hotel.getCity());
        }
        if (hotel.getRatingAvg() != null) {
            // Ratings are review averages such as 4.666..., so one decimal is enough.
            location.add(String.format(Locale.ROOT, "%.1f★", hotel.getRatingAvg()));
        }
        return location.toString();
    }

    private static String rooms(Hotel hotel) {
        List<Room> rooms = bookableRooms(hotel);
        if (rooms.isEmpty()) {
            return "chưa có phòng nhận đặt";
        }
        return rooms.stream().map(HotelCatalogPrompt::room).collect(Collectors.joining(" | "));
    }

    private static String room(Room room) {
        String description = room.getName() + " " + pricePerNight(room);
        return room.getCapacity() == null ? description : description + " (tối đa " + room.getCapacity() + " khách)";
    }

    private static String roomAt(Room room) {
        return room.getName() + " tại " + room.getHotel().getName() + " - " + pricePerNight(room);
    }

    // BookingService rejects rooms without a positive price, so the assistant should not offer them.
    private static List<Room> bookableRooms(Hotel hotel) {
        if (hotel.getRooms() == null) {
            return List.of();
        }
        return hotel.getRooms().stream()
                .filter(Objects::nonNull)
                .filter(room -> room.getPricePerNight() != null && room.getPricePerNight() > 0)
                .sorted(BY_PRICE_THEN_NAME)
                .toList();
    }

    private static String pricePerNight(Room room) {
        return NumberFormat.getIntegerInstance(VIETNAMESE).format(Math.round(room.getPricePerNight())) + "đ/đêm";
    }
}
