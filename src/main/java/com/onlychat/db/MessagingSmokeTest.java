package com.onlychat.db;

import com.onlychat.model.Group;
import com.onlychat.model.Message;
import com.onlychat.model.User;

import java.util.List;

/**
 * MessagingSmokeTest.java
 *
 * Exercises MessageDao + GroupDao end-to-end against a real SQLite file.
 * Prints [OK]/[FAIL] per check; exits non-zero on the first failure.
 *
 * Run:
 *   mvn package
 *   java -cp target/onlychat.jar com.onlychat.db.MessagingSmokeTest
 *
 * Expected last line: "All messaging checks passed."
 */
public class MessagingSmokeTest {

    public static void main(String[] args) {
        Database.init();

        UserDao     users    = new UserDao();
        MessageDao  messages = new MessageDao();
        GroupDao    groups   = new GroupDao();

        // Three fresh users (unique per run so re-running works).
        long stamp = System.currentTimeMillis();
        User alice = users.register("alice-" + stamp, "pw1234");
        User bob   = users.register("bob-"   + stamp, "pw1234");
        User carol = users.register("carol-" + stamp, "pw1234");
        ok("Registered 3 users: " + alice.id + ", " + bob.id + ", " + carol.id);

        // ---- Direct messages --------------------------------------------
        Message m1 = messages.save(alice.id, bob.id, null, "hi bob");
        Message m2 = messages.save(bob.id,   alice.id, null, "hey alice");
        check(m1.id < m2.id, "Message ids are strictly increasing", "Message ids NOT increasing!");
        check(m1.ts > 0 && m2.ts >= m1.ts, "Timestamps assigned and monotonic", "Timestamps broken!");

        // from_username is joined in
        check(m1.fromUsername.startsWith("alice-"), "from_username joined on save",
              "from_username missing on save!");

        // ---- Create a group with all three ------------------------------
        int gid = groups.create("stage3-" + stamp, alice.id, List.of(bob.id, carol.id));
        List<Integer> members = groups.getMembers(gid);
        check(members.contains(alice.id) && members.contains(bob.id) && members.contains(carol.id),
              "Group has all three members: " + members,
              "Group members wrong: " + members);
        check(members.size() == 3, "No duplicate members (creator added once)", "Duplicate members!");

        check(groups.isMember(gid, alice.id),  "isMember() true for member", "isMember() false for member!");
        check(!groups.isMember(gid, 999999),   "isMember() false for non-member", "isMember() true for non-member!");

        // ---- Group messages ---------------------------------------------
        Message g1 = messages.save(alice.id, null, gid, "hello everyone");
        Message g2 = messages.save(bob.id,   null, gid, "hi all");
        check(g1.isGroupMessage() && g1.toGroup == gid, "Group message routed to group " + gid,
              "Group message not tagged as group!");

        // ---- Visibility: Carol should see the 2 group msgs but no direct chat
        List<Message> carolAll = messages.getForUserSince(carol.id, 0);
        long carolDirect = carolAll.stream().filter(Message::isDirectMessage).count();
        long carolGroup  = carolAll.stream().filter(Message::isGroupMessage ).count();
        check(carolDirect == 0, "Carol sees 0 direct messages", "Carol sees direct msgs she shouldn't: " + carolDirect);
        check(carolGroup  == 2, "Carol sees 2 group messages",  "Carol group msg count wrong: " + carolGroup);

        // ---- Visibility: Alice should see her 2 direct + 2 group = 4 total
        List<Message> aliceAll = messages.getForUserSince(alice.id, 0);
        check(aliceAll.size() >= 4, "Alice sees at least 4 messages (2 direct + 2 group): " + aliceAll.size(),
              "Alice message count wrong: " + aliceAll.size());

        // ---- Ordering: must be sorted by id ascending
        boolean sorted = true;
        for (int i = 1; i < aliceAll.size(); i++) {
            if (aliceAll.get(i).id <= aliceAll.get(i - 1).id) { sorted = false; break; }
        }
        check(sorted, "Results are sorted by id ascending", "Results NOT sorted by id!");

        // ---- since_id cursor: replay from after m2 should drop m1 and m2
        List<Message> afterM2 = messages.getForUserSince(alice.id, m2.id);
        boolean excluded = afterM2.stream().noneMatch(m -> m.id == m1.id || m.id == m2.id);
        check(excluded, "since_id filter excludes older messages",
              "since_id filter FAILED to exclude older messages!");

        // ---- Invalid inputs
        try {
            messages.save(alice.id, bob.id, gid, "both targets");
            fail("save() accepted BOTH toUser and toGroup!");
        } catch (MessageDao.InvalidInputException e) {
            ok("save() rejects both-targets: " + e.getMessage());
        }
        try {
            messages.save(alice.id, null, null, "no target");
            fail("save() accepted NO target!");
        } catch (MessageDao.InvalidInputException e) {
            ok("save() rejects no-target: " + e.getMessage());
        }
        try {
            messages.save(alice.id, bob.id, null, "");
            fail("save() accepted empty body!");
        } catch (MessageDao.InvalidInputException e) {
            ok("save() rejects empty body: " + e.getMessage());
        }

        // ---- listForUser returns the group we just made
        List<Group> aliceGroups = groups.listForUser(alice.id);
        boolean found = aliceGroups.stream().anyMatch(g -> g.id == gid);
        check(found, "listForUser includes the new group",
              "listForUser missing the new group!");

        // Each listed group has members pre-filled
        Group one = aliceGroups.stream().filter(g -> g.id == gid).findFirst().orElse(null);
        check(one != null && one.members.size() == 3,
              "Listed group carries full member list",
              "Listed group members missing!");

        System.out.println("---");
        System.out.println("All messaging checks passed.");
    }

    private static void ok(String msg)   { System.out.println("[OK]   " + msg); }
    private static void fail(String msg) { System.out.println("[FAIL] " + msg); System.exit(1); }
    private static void check(boolean cond, String okMsg, String failMsg) {
        if (cond) ok(okMsg); else fail(failMsg);
    }
}
