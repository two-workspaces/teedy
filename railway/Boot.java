package railway;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.Executors;

/**
 * Added by the Railway template (two-workspaces/teedy); not part of Teedy. Runs before Teedy:
 * checks the variables and the volume and waits for Postgres. Whatever would stop Teedy shows a
 * page saying what to fix, and the deploy stays up instead of restarting in a loop.
 * Exits with 0 when Teedy can start. "Boot TITLE BODY" only shows a page, for ten minutes.
 */
public class Boot {
    private static HttpServer server;
    private static volatile byte[] page;
    private static String shown;

    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            show(args[0], args[1]);
            Thread.sleep(600_000);
            System.exit(0);
        }

        if (System.getenv("RAILWAY_ENVIRONMENT") != null && !"false".equals(System.getenv("VOLUME_CHECK"))
                && Files.readAllLines(Path.of("/proc/self/mounts")).stream().noneMatch(l -> l.split(" ")[1].equals("/data"))) {
            stop("Attach a volume at /data", "Teedy keeps every uploaded file and the search index in /data, and this "
                    + "service has no volume there, so they would be lost at the next deploy.\nRight-click the service on the "
                    + "Railway canvas, choose Attach volume, and enter /data as the mount path.");
        }

        String password = env("TEEDY_ADMIN_PASSWORD");
        if (!password.matches("[\\x21-\\x7e]{12,50}")) {
            stop("TEEDY_ADMIN_PASSWORD needs 12 to 50 characters", "It is the password of the user admin. Use letters, "
                    + "digits and punctuation, without spaces. Teedy doesn't start without it, because its own default "
                    + "password is public.");
        }

        String base = env("DOCS_BASE_URL");
        if (!base.matches("https://[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?/*")) {
            stop("DOCS_BASE_URL is not an https address", "DOCS_BASE_URL is the address people open, used in the links Teedy "
                    + "emails: for example https://docs.example.com, without a path.\nThe template sets it to "
                    + "https://${{RAILWAY_PUBLIC_DOMAIN}}. If it already says that, give this service a public domain "
                    + "under Settings, Networking.");
        }

        number("DOCS_GLOBAL_QUOTA", 1, Long.MAX_VALUE, "a number of bytes");
        number("DATABASE_POOL_SIZE", 2, 100, "a number from 2 to 100");
        number("DOCS_SMTP_PORT", 1, 65535, "a port number, for example 587");
        number("DOCS_BCRYPT_WORK", 4, 16, "a number from 4 to 16");

        String url = env("DATABASE_URL");
        if (!url.matches("jdbc:postgresql://[^/\\s]+/[^/\\s]+") || env("DATABASE_USER").isEmpty()) {
            stop("DATABASE_URL is not a JDBC address of Postgres", "Teedy needs DATABASE_URL in the form "
                    + "jdbc:postgresql://host:5432/database, and the user and password in DATABASE_USER and "
                    + "DATABASE_PASSWORD.\nIn the template they point at the bundled Postgres with ${{…}} references; put "
                    + "those back.");
        }
        waitForPostgres(url);
        System.exit(0);
    }

    private static void waitForPostgres(String url) throws InterruptedException {
        Properties settings = new Properties();
        settings.setProperty("user", env("DATABASE_USER"));
        settings.setProperty("password", env("DATABASE_PASSWORD"));
        settings.setProperty("connectTimeout", "5");
        settings.setProperty("socketTimeout", "10");
        long start = System.nanoTime();
        for (int attempt = 1; ; attempt++) {
            String title;
            String body;
            try (Connection db = DriverManager.getConnection(url, settings); Statement statement = db.createStatement()) {
                statement.execute("select 1");
                return;
            } catch (SQLException e) {
                String host = url.replaceFirst("jdbc:postgresql://([^/]+)/.*", "$1");
                String state = String.valueOf(e.getSQLState());
                if (state.startsWith("28")) {
                    title = "Postgres refused the password";
                    body = "Postgres at " + host + " refused DATABASE_USER or DATABASE_PASSWORD. Put the template's references "
                            + "back.\nPostgres keeps the password of its first start: changing the variable there later "
                            + "doesn't change it.";
                } else if (state.equals("3D000")) {
                    title = "the database doesn't exist";
                    body = "Postgres at " + host + " has no database of the name in DATABASE_URL. Correct the name, or "
                            + "create the database.";
                } else {
                    title = "Postgres is not answering";
                    body = "Teedy can't reach Postgres at " + host + " (DATABASE_URL). Check that the Postgres service is "
                            + "running.\nTeedy starts by itself once it answers.";
                }
                if (attempt == 1) {
                    System.out.println("railway: waiting for Postgres at " + host + " (" + title + ")");
                }
            }
            // Some grace first: on a first deploy Postgres is still starting.
            if (System.nanoTime() - start > 90_000_000_000L) {
                show(title, body);
            }
            Thread.sleep(server == null ? 2000 : 10_000);
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value;
    }

    private static void number(String name, long min, long max, String what) throws InterruptedException {
        String value = env(name);
        if (value.isEmpty()) {
            return;
        }
        try {
            long n = Long.parseLong(value);
            if (n >= min && n <= max) {
                return;
            }
        } catch (NumberFormatException e) {
            // falls through to the page
        }
        stop(name + " is not valid", "Set " + name + " to " + what + ", or remove it.");
    }

    /** Stays on the page: changing a variable redeploys the service. */
    private static void stop(String title, String body) throws InterruptedException {
        show(title, body);
        Thread.sleep(Long.MAX_VALUE);
    }

    private static void show(String title, String body) {
        if (!title.equals(shown)) {
            System.out.println("railway: " + title + "\nrailway:   " + body.replace("\n", "\nrailway:   "));
        }
        shown = title;
        page = ("""
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="refresh" content="30">
                <title>Teedy is not running</title>
                <style>body{font:16px/1.5 system-ui,sans-serif;max-width:42rem;margin:4rem auto;padding:0 1rem;color:#222}
                h1{font-size:1.4rem}p{white-space:pre-line}</style></head>
                <body><h1>Teedy is not running: %s</h1><p>%s</p>
                <p>Variables are in the service's Variables tab on Railway. The deploy logs have the details.
                This page reloads every 30 seconds.</p></body></html>
                """).formatted(escape(title), escape(body)).getBytes(StandardCharsets.UTF_8);
        if (server != null) {
            return;
        }
        try {
            server = HttpServer.create(new InetSocketAddress(Integer.parseInt(System.getenv("PORT"))), 0);
        } catch (Exception e) {
            System.out.println("railway: the page could not be served: " + e);
            return;
        }
        server.createContext("/", exchange -> {
            // Railway's healthcheck asks for /api/app. Other API calls must not take the page for an answer.
            String path = exchange.getRequestURI().getPath();
            boolean read = exchange.getRequestMethod().equals("GET");
            int status = read && (path.equals("/api/app") || !path.startsWith("/api/")) ? 200 : 503;
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Retry-After", "30");
            exchange.sendResponseHeaders(status, page.length);
            exchange.getResponseBody().write(page);
            exchange.close();
        });
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
