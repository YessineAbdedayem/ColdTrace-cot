package tn.supcom.coldtrace.db;

import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.UpdateOptions;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Produces;
import org.bson.Document;
import tn.supcom.coldtrace.core.db.MongoSettings;
import tn.supcom.coldtrace.model.Incident;
import tn.supcom.coldtrace.model.Threshold;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the single MongoClient and exposes the ColdTrace database for injection.
 * Where the database is (MONGO_URI) is read the same way as in the IAM: MongoSettings, in middleware/core.
 */
@ApplicationScoped
public class MongoProducer {

    private static final Logger LOG = Logger.getLogger(MongoProducer.class.getName());

    private MongoClient client;
    private String dbName;

    @PostConstruct
    void init() {
        MongoSettings settings = MongoSettings.fromEnvironment();
        dbName = settings.database();
        client = MongoClients.create(settings.connection());
        LOG.info("MongoDB client for " + settings.describe());
    }

    /** Runs before the MQTT listener (lower priority value = earlier). */
    void onStartup(@Observes @Priority(1) Startup event) {
        try {
            ensureReady();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Could not prepare MongoDB (is MongoDB reachable?)", e);
        }
    }

    /** Also called by ingestion after an outage; failures must keep events pending. */
    public void ensureReady() {
            // Same names and keys as gateway-iot/mongo/init-app-user.sh, so both can run on one database.
            MongoCollection<Document> measurements = database().getCollection("measurements");
            boolean uniqueMessageId = false;
            try { for (Document index : measurements.listIndexes()) {
                if (new Document("msgId", 1).equals(index.get("key")) && Boolean.TRUE.equals(index.get("unique"))) uniqueMessageId = true;
            } } catch (com.mongodb.MongoCommandException e) { if (e.getErrorCode() != 26) throw e; }
            if (!uniqueMessageId) measurements.createIndex(Indexes.ascending("msgId"),
                    new IndexOptions().unique(true).name("msgId_unique"));
            measurements.createIndex(
                    Indexes.compoundIndex(Indexes.ascending("siteId", "sensorId"), Indexes.descending("ts")),
                    new IndexOptions().name("site_sensor_ts"));
            measurements.createIndex(Indexes.compoundIndex(Indexes.ascending("sensorId"), Indexes.descending("ts")),
                    new IndexOptions().name("sensor_ts"));
            LOG.info("MongoDB ready, measurements indexes ensured");

            // At most one open incident per sensor and metric.
            database().getCollection("incidents").createIndex(
                    Indexes.ascending("sensorId", "metric"),
                    new IndexOptions().unique(true).name("one_open_incident")
                            .partialFilterExpression(Filters.eq("status", Incident.OPEN)));
            insertMissingThresholds();
            LOG.info("Alert indexes and default thresholds ensured");
    }

    /** Adds the default limits only for profiles that have none, so later edits are kept. */
    private void insertMissingThresholds() {
        MongoCollection<Document> thresholds = database().getCollection("thresholds");
        for (Threshold threshold : Threshold.DEFAULTS) {
            Document fields = threshold.toDocument();
            fields.remove("_id");
            thresholds.updateOne(
                    Filters.eq("_id", threshold.getProfile()),
                    new Document("$setOnInsert", fields),
                    new UpdateOptions().upsert(true));
        }
    }

    @Produces
    public MongoDatabase database() {
        return client.getDatabase(dbName).withWriteConcern(WriteConcern.JOURNALED);
    }

    @PreDestroy
    void close() {
        if (client != null) {
            client.close();
        }
    }
}
