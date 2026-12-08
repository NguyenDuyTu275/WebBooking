package com.Nhom2.booking.service;

import com.Nhom2.booking.entity.Hotel;
import com.Nhom2.booking.entity.Room;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class HotelCatalogPromptTest {

    @Test
    void listsEveryHotelWithItsRoomsFromCheapestToMostExpensive() {
        Hotel lakeside = hotel("Lakeside", "Hà Nội", 4.8,
                room("Suite", 3_800_000.0, 4), room("Classic Double", 1_200_000.0, 2));
        Hotel riverside = hotel("Riverside", "Đà Nẵng", null, room("Deluxe", 950_000.0, null));

        String catalog = HotelCatalogPrompt.describe(List.of(lakeside, riverside));

        assertThat(catalog).contains(
                "1. Lakeside (Hà Nội, 4.8★): Classic Double 1.200.000đ/đêm (tối đa 2 khách)"
                        + " | Suite 3.800.000đ/đêm (tối đa 4 khách)",
                "2. Riverside (Đà Nẵng): Deluxe 950.000đ/đêm");
    }

    @Test
    void namesTheCheapestAndMostExpensiveRoomsAndTheCities() {
        Hotel lakeside = hotel("Lakeside", "Hà Nội", 4.8,
                room("Suite", 3_800_000.0, 4), room("Classic Double", 1_200_000.0, 2));
        Hotel riverside = hotel("Riverside", "Đà Nẵng", 4.5, room("Deluxe", 950_000.0, 2));
        Hotel oldQuarter = hotel("Old Quarter", "Hà Nội", 4.4, room("Standard", 1_100_000.0, 2));

        String catalog = HotelCatalogPrompt.describe(List.of(lakeside, riverside, oldQuarter));

        assertThat(catalog).contains(
                "PHÒNG RẺ NHẤT: Deluxe tại Riverside - 950.000đ/đêm",
                "PHÒNG ĐẮT NHẤT: Suite tại Lakeside - 3.800.000đ/đêm",
                "THÀNH PHỐ CÓ KHÁCH SẠN: Hà Nội, Đà Nẵng");
    }

    @Test
    void roundsRatingsThatComeFromAveragedReviews() {
        String catalog = HotelCatalogPrompt.describe(List.of(
                hotel("Lakeside", "Hà Nội", 4.666666, room("Deluxe", 1_000_000.0, 2))));

        assertThat(catalog).contains("1. Lakeside (Hà Nội, 4.7★)");
    }

    @Test
    void leavesOutRoomsThatCannotBeBookedBecauseTheyHaveNoPrice() {
        Hotel lakeside = hotel("Lakeside", "Hà Nội", 4.5, room("Unpriced", null, 2), room("Zero", 0.0, 2));

        String catalog = HotelCatalogPrompt.describe(List.of(lakeside));

        assertThat(catalog)
                .contains("1. Lakeside (Hà Nội, 4.5★): chưa có phòng nhận đặt")
                .doesNotContain("Unpriced", "Zero", "PHÒNG RẺ NHẤT", "PHÒNG ĐẮT NHẤT");
    }

    @Test
    void saysSoWhenThereAreNoHotelsYet() {
        assertThat(HotelCatalogPrompt.describe(List.of()))
                .isEqualTo("Hiện chưa có khách sạn nào trong hệ thống.");
    }

    private static Hotel hotel(String name, String city, Double rating, Room... rooms) {
        Hotel hotel = new Hotel();
        hotel.setName(name);
        hotel.setCity(city);
        hotel.setRatingAvg(rating);
        for (Room room : rooms) {
            room.setHotel(hotel);
        }
        // Rooms arrive from a JPA Set in no particular order.
        hotel.setRooms(Set.of(rooms));
        return hotel;
    }

    private static Room room(String name, Double price, Integer capacity) {
        Room room = new Room();
        room.setName(name);
        room.setPricePerNight(price);
        room.setCapacity(capacity);
        return room;
    }
}
