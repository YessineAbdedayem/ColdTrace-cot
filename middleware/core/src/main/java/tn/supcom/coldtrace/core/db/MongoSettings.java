package tn.supcom.coldtrace.core.db;

import com.mongodb.ConnectionString;

/**
 * Where the ColdTrace database is, read from the MONGO_URI environment variable, the same way in every service.
 * The URI uses the platform's app user, e.g. mongodb://USER:PASSWORD@mongo:27017/coldtrace?authSource=coldtrace;
 * the database name comes from its path.
 *
 * @param connection what MongoClients.create needs
 * @param database   the database name ("coldtrace" when the URI has no path)
 */
public record MongoSettings(ConnectionString connection, String database) {

    public static final String DEFAULT_URI = "mongodb://localhost:27017/coldtrace";
    public static final String DEFAULT_DATABASE = "coldtrace";

    /** From MONGO_URI, or a local server without authentication when it is not set. */
    public static MongoSettings fromEnvironment() {
        return of(System.getenv("MONGO_URI"));
    }

    public static MongoSettings of(String uri) {
        ConnectionString cs = new ConnectionString(uri == null || uri.isBlank() ? DEFAULT_URI : uri.trim());
        return new MongoSettings(cs, cs.getDatabase() == null ? DEFAULT_DATABASE : cs.getDatabase());
    }

    /** A line safe for the logs: hosts, database and user, never the password (never log the URI itself). */
    public String describe() {
        return "hosts " + connection.getHosts() + ", database '" + database + "'"
                + (connection.getUsername() == null ? " (no authentication)" : ", user '" + connection.getUsername() + "'");
    }
}
