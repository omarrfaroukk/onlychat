package com.onlychat.db;

import com.onlychat.model.User;

/**
 * AuthSmokeTest.java
 *
 * Standalone smoke test for Stage 2 (UserDao + AuthService).
 * Prints [OK]/[FAIL] lines so you can tell at a glance if auth works
 * without needing Person 1 or Person 2's code to exist yet.
 *
 * Run:
 *   mvn package
 *   java -cp target/onlychat.jar com.onlychat.db.AuthSmokeTest
 *
 * Expected last line: "All auth checks passed."
 */
public class AuthSmokeTest {

    public static void main(String[] args) {
        Database.init();

        UserDao      users = new UserDao();
        AuthService  auth  = new AuthService();

        // Unique username per run so re-running the test doesn't collide.
        String username = "demo-" + System.currentTimeMillis();
        String password = "hunter2";

        // 1) Register
        User u = users.register(username, password);
        ok("Registered user id=" + u.id + " username=" + u.username);

        // 2) Wrong password must be rejected
        User wrong = users.authenticate(username, "nope");
        check(wrong == null, "Wrong password rejected", "Wrong password ACCEPTED!");

        // 3) Right password must be accepted and return the same user
        User right = users.authenticate(username, password);
        check(right != null && right.id == u.id,
              "Correct password accepted",
              "Correct password REJECTED!");

        // 4) Unknown username must also return null (not throw)
        User unknown = users.authenticate("no-such-user-xyz", password);
        check(unknown == null, "Unknown username rejected", "Unknown username ACCEPTED!");

        // 5) Duplicate username must throw UsernameTakenException
        try {
            users.register(username, "another");
            fail("Duplicate username ACCEPTED!");
        } catch (UserDao.UsernameTakenException e) {
            ok("Duplicate username rejected: " + e.getMessage());
        }

        // 6) Empty password must throw InvalidInputException
        try {
            users.register("someoneelse-" + System.currentTimeMillis(), "");
            fail("Empty password ACCEPTED!");
        } catch (UserDao.InvalidInputException e) {
            ok("Empty password rejected: " + e.getMessage());
        }

        // 7) Session lifecycle
        String token = auth.createSession(u.id);
        ok("Created session, token length=" + token.length());

        Integer uid = auth.validateSession(token);
        check(uid != null && uid == u.id,
              "Session resolves to user " + uid,
              "Session validation returned " + uid);

        // 8) Bad / missing token must return null
        check(auth.validateSession("not-a-real-token") == null,
              "Bad token rejected", "Bad token ACCEPTED!");
        check(auth.validateSession(null) == null,
              "Null token rejected", "Null token ACCEPTED!");
        check(auth.validateSession("") == null,
              "Empty token rejected", "Empty token ACCEPTED!");

        // 9) Revoked token must stop working
        auth.revokeSession(token);
        check(auth.validateSession(token) == null,
              "Revoked token rejected", "Revoked token STILL VALID!");

        System.out.println("---");
        System.out.println("All auth checks passed.");
    }

    // ---- tiny helpers so output stays clean ------------------------------
    private static void ok(String msg)   { System.out.println("[OK]   " + msg); }
    private static void fail(String msg) { System.out.println("[FAIL] " + msg); System.exit(1); }
    private static void check(boolean cond, String okMsg, String failMsg) {
        if (cond) ok(okMsg); else fail(failMsg);
    }
}
