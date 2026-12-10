package com.onlychat;

import com.onlychat.db.AuthService;
import com.onlychat.db.Database;
import com.onlychat.db.GroupDao;
import com.onlychat.db.MessageDao;
import com.onlychat.db.UserDao;
import com.onlychat.protocol.MessageRouter;
import com.onlychat.protocol.RestHandler;
import com.onlychat.server.ConnectionRegistry;
import com.onlychat.server.MetricsService;
import com.onlychat.server.WebSocketHandler;
import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;

/**
 * Main.java
 *
 * Starts the whole server. Run from the repo root:
 *   mvn package && java -jar target/onlychat.jar
 *
 * Order matters:
 *   1. Database first, so a broken DB stops the server immediately instead of failing
 *      on the first login.
 *   2. Objects are created bottom-up: each one only needs things created before it.
 *      Everyone shares ONE registry and ONE metrics object, so the WebSocket side and
 *      the HTTP side see the same connections and the same numbers.
 *   3. Routes are registered, THEN the server starts listening.
 */
public class Main {

    private static final int PORT = 7000;

    public static void main(String[] args) {
        // 1. Create data/onlychat.db and its tables (safe to call every start).
        Database.init();

        // 2. Data layer (Person 4).
        UserDao userDao       = new UserDao();
        MessageDao messageDao = new MessageDao();
        GroupDao groupDao     = new GroupDao();
        AuthService auth      = new AuthService();

        // 3. Server core (this package).
        ConnectionRegistry registry = new ConnectionRegistry();
        MetricsService metrics      = new MetricsService(registry);

        // 4. Protocol layer (Person 2).
        MessageRouter router    = new MessageRouter(messageDao, userDao, groupDao, registry, metrics);
        RestHandler restHandler = new RestHandler(userDao, messageDao, groupDao, auth, router, metrics);
        WebSocketHandler webSocketHandler = new WebSocketHandler(auth, registry, router);

        // 5. Javalin itself.
        Javalin app = Javalin.create(config -> {
            // Serve client/index.html, app.js, styles.css from the client/ folder on disk.
            // EXTERNAL = a normal folder relative to where you run java, not inside the jar.
            config.staticFiles.add("client", Location.EXTERNAL);
            // No JSON mapper is registered: nothing in the server calls ctx.json() or
            // bodyAsClass() (Person 2 confirmed none of his routes do), and the
            // pom has no Jackson. If anyone starts using ctx.json(), they must add a mapper.
        });

        // 6. Routes.
        app.ws("/ws", ws -> webSocketHandler.configure(ws));
        restHandler.register(app);

        // 7. Start listening. Giving only a port (no host) makes Jetty listen on EVERY
        //    network interface, so phones on the same Wi-Fi can reach
        //    http://<laptop-ip>:7000, not only localhost.
        app.start(PORT);
        System.out.println("[Main] OnlyChat running on port " + PORT
                + " -> open http://localhost:" + PORT + " or http://<laptop-ip>:" + PORT);
    }
}
