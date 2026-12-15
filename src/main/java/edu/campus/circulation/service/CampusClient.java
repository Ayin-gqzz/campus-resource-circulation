package edu.campus.circulation.service;

import edu.campus.circulation.domain.MeetupLocation;
import edu.campus.circulation.repository.JdbcNotificationRepository.Notice;
import edu.campus.circulation.service.DemoService.*;
import java.time.Instant;
import java.util.List;

public interface CampusClient {
    List<Category> categories();
    default Snapshot snapshot(Profile actor, String keyword, Long category) {
        return new Snapshot(market(keyword, category), history(actor), credit(actor), myItems(actor),
                joinedAt(actor), notifications(actor), List.of());
    }
    List<Item> market(String keyword, Long category);
    List<Exchange> history(Profile actor);
    Credit credit(Profile actor);
    List<OwnedItem> myItems(Profile actor);
    Instant joinedAt(Profile actor);
    List<Notice> notifications(Profile actor);
    void submitListing(Profile actor, Draft draft, List<String> photos);
    List<String> photos(long itemId);
    void replacePhotos(Profile actor, long itemId, List<String> photos);
    long request(Profile actor, long itemId, String message, int quantity);
    void transition(Profile actor, long exchangeId, Action action, Integer version);
    void sendMessage(Profile actor, long exchangeId, String message);
    void proposeTerms(Profile actor, long exchangeId, Long price, MeetupLocation location, Instant time);
    void counterProposal(Profile actor, long exchangeId, long proposalId, Long price, MeetupLocation location, Instant time);
    void respondToProposal(Profile actor, long exchangeId, long proposalId, boolean agree);
    void withdrawProposal(Profile actor, long exchangeId, long proposalId);
    void fillMeetupLocation(Profile actor, long itemId, MeetupLocation location, Instant time);
    void review(Profile actor, long exchangeId, int rating, String text);
    void markNotificationRead(Profile actor, long noticeId);
    PeerProfile sellerProfile(Profile actor, long itemId);
    PeerProfile peerProfile(Profile actor, long exchangeId);

    record Snapshot(List<Item> items, List<Exchange> history, Credit credit, List<OwnedItem> ownedItems,
                    Instant joinedAt, List<Notice> notices, List<Profile> people) {}
}
