package railway;

import at.favre.lib.crypto.bcrypt.BCrypt;
import com.sismics.util.context.ThreadLocalContext;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Added by the Railway template (two-workspaces/teedy); not part of Teedy. A servlet filter that
 * is first in the chain, and whose init() runs after Teedy has created its database and before
 * Jetty answers a request:
 *
 * - init() replaces the public default password of "admin". Teedy can do that from a variable,
 *   but it only logs an error when it fails and opens with admin/admin. Here the process stops.
 * - a request that changes something must come from Teedy's own pages (CVE-2024-54851)
 * - after 10 failed sign-ins in 15 minutes an address has to wait; Teedy has no limit
 * - the answer to a change is sent once it is in the database. Teedy answers first and commits
 *   after, up to a second later on a busy service, so the next request may not find the document
 * - the session cookie is Secure and SameSite, and the session list shows the visitor's address
 *
 * isShare() is called from BaseResource, which the Dockerfile changes.
 */
public class Front implements Filter {
    private static final int LIMIT = 10;
    private static final long PERIOD = 15 * 60_000L;
    private static final Map<String, long[]> FAILED = new ConcurrentHashMap<>();

    /** True when the ID is a share link that exists, not a user or group ID such as "admin" (CVE-2026-142322). */
    public static boolean isShare(String id) {
        return !ThreadLocalContext.get().getEntityManager()
                .createNativeQuery("select SHA_ID_C from T_SHARE where SHA_ID_C = :id and SHA_DELETEDATE_D is null")
                .setParameter("id", id).getResultList().isEmpty();
    }

    @Override
    public void init(FilterConfig config) {
        try {
            admin();
        } catch (Throwable e) {
            System.err.println("railway: the administrator's password could not be set, stopping: " + e);
            Runtime.getRuntime().halt(1);
        }
        try (Connection db = connect()) {
            Resume.start(db);
        } catch (Throwable e) {
            System.out.println("railway: could not look for files that still have to be read: " + e);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(System.getenv("DATABASE_URL"),
                System.getenv("DATABASE_USER"), System.getenv("DATABASE_PASSWORD"));
    }

    private static void admin() throws SQLException {
        String password = System.getenv("TEEDY_ADMIN_PASSWORD");
        if (password == null || password.length() < 12) {
            throw new IllegalStateException("TEEDY_ADMIN_PASSWORD is missing");
        }
        try (Connection db = connect()) {
            db.setAutoCommit(false);
            run(db, "create table if not exists RAILWAY_STATE (NAME varchar(50) primary key, VALUE varchar(200) not null)");
            String current = one(db, "select USE_PASSWORD_C from T_USER where USE_ID_C = 'admin'");
            if (current == null) {
                throw new IllegalStateException("there is no user admin in the database");
            }
            // The value of the variable that was used last, as a hash. A new value is a reset.
            String applied = one(db, "select VALUE from RAILWAY_STATE where NAME = 'admin_password'");
            boolean isDefault = matches("admin", current);
            boolean isNew = applied != null && !matches(password, applied);
            if (isDefault || isNew) {
                run(db, "update T_USER set USE_PASSWORD_C = ? where USE_ID_C = 'admin'", hash(password));
                run(db, "delete from T_AUTHENTICATION_TOKEN where AUT_IDUSER_C = 'admin'");
                System.out.println("railway: the password of the user admin is TEEDY_ADMIN_PASSWORD now");
            }
            if (applied == null || isNew) {
                run(db, "insert into RAILWAY_STATE (NAME, VALUE) values ('admin_password', ?) "
                        + "on conflict (NAME) do update set VALUE = excluded.VALUE", hash(password));
            }
            db.commit();
            if (matches("admin", one(db, "select USE_PASSWORD_C from T_USER where USE_ID_C = 'admin'"))) {
                throw new IllegalStateException("the default password is still set");
            }
        }
    }

    private static boolean matches(String password, String hash) {
        return BCrypt.verifyer().verify(password.toCharArray(), hash.toCharArray()).verified;
    }

    private static String hash(String password) {
        return BCrypt.withDefaults().hashToString(10, password.toCharArray());
    }

    private static String one(Connection db, String sql) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(sql); ResultSet row = statement.executeQuery()) {
            return row.next() ? row.getString(1) : null;
        }
    }

    private static void run(Connection db, String sql, String... values) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            statement.executeUpdate();
        }
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain) throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) req;
        HttpServletResponse response = (HttpServletResponse) res;
        boolean writes = switch (request.getMethod()) {
            case "GET", "HEAD", "OPTIONS" -> false;
            default -> true;
        };
        if (writes && fromAnotherSite(request)) {
            refuse(response, 403, "CrossSite", "This request came from another site.");
            return;
        }

        // Railway's edge sets X-Real-IP itself; X-Forwarded-For can start with what the visitor sent.
        String realIp = request.getHeader("X-Real-IP");
        String address = realIp == null || realIp.isBlank() ? request.getRemoteAddr() : realIp.strip();
        boolean guarded = writes && request.getPathInfo() != null
                && request.getPathInfo().matches("/+user/+(login|password_lost)/*");
        if (guarded && tooMany(address)) {
            response.setHeader("Retry-After", "900");
            refuse(response, 429, "TooManyAttempts", "Too many attempts from your address. Try again in 15 minutes.");
            return;
        }

        // The only answer to a POST that isn't short: a download of several files, which changes nothing.
        boolean hold = writes && !String.valueOf(request.getPathInfo()).matches("/+file/+zip/*");
        Held held = new Held();
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override
            public String getHeader(String name) {
                return "x-forwarded-for".equalsIgnoreCase(name) ? address : super.getHeader(name);
            }
        }, new HttpServletResponseWrapper(response) {
            private final boolean https = "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));

            @Override
            public void addHeader(String name, String value) {
                super.addHeader(name, cookie(name, value, https));
            }

            @Override
            public void setHeader(String name, String value) {
                super.setHeader(name, cookie(name, value, https));
            }

            @Override
            public ServletOutputStream getOutputStream() throws IOException {
                return hold ? held : super.getOutputStream();
            }

            @Override
            public void flushBuffer() throws IOException {
                if (!hold) {
                    super.flushBuffer();
                }
            }

            @Override
            public void sendError(int status) throws IOException {
                held.bytes.reset();
                super.sendError(status);
            }

            @Override
            public void sendError(int status, String message) throws IOException {
                held.bytes.reset();
                super.sendError(status, message);
            }
        });
        if (held.bytes.size() > 0) {
            held.bytes.writeTo(response.getOutputStream());
        }

        if (guarded && (response.getStatus() == 403 || request.getPathInfo().contains("password_lost"))) {
            FAILED.compute(address, (key, old) -> {
                long now = System.currentTimeMillis();
                return old == null || now - old[0] > PERIOD ? new long[]{now, 1} : new long[]{old[0], old[1] + 1};
            });
        }
    }

    /** Keeps an answer in memory; the answers to changes are a few hundred bytes of JSON. */
    private static class Held extends ServletOutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override
        public void write(int b) {
            bytes.write(b);
        }

        @Override
        public void write(byte[] b, int offset, int length) {
            bytes.write(b, offset, length);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            throw new IllegalStateException("not asynchronous");
        }
    }

    private static String cookie(String name, String value, boolean https) {
        return value == null || !"Set-Cookie".equalsIgnoreCase(name) ? value
                : value + (https ? ";Secure" : "") + ";SameSite=Lax";
    }

    /** Browsers send Origin with every request that isn't GET; the Android app and scripts send none. */
    private static boolean fromAnotherSite(HttpServletRequest request) {
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) {
            return true;
        }
        String origin = request.getHeader("Origin");
        if (origin == null) {
            return false;
        }
        try {
            String host = String.valueOf(request.getHeader("Host")).toLowerCase(Locale.ROOT);
            return !host.equals(String.valueOf(URI.create(origin).getRawAuthority()).toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static boolean tooMany(String address) {
        long now = System.currentTimeMillis();
        if (FAILED.size() > 10_000) {
            for (Iterator<long[]> i = FAILED.values().iterator(); i.hasNext(); ) {
                if (now - i.next()[0] > PERIOD) {
                    i.remove();
                }
            }
        }
        long[] failed = FAILED.get(address);
        return failed != null && now - failed[0] <= PERIOD && failed[1] >= LIMIT;
    }

    private static void refuse(HttpServletResponse response, int status, String type, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getOutputStream().write(("{\"type\":\"" + type + "\",\"message\":\"" + message + "\"}")
                .getBytes(StandardCharsets.UTF_8));
    }
}
