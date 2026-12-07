package tn.supcom.coldtrace.iam.db;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import tn.supcom.coldtrace.core.db.MongoSettings;

import java.util.logging.Logger;

/**
 * The IAM's MongoDB database (users live in coldtrace.users). Where it is (MONGO_URI) is read the same way as in the
 * API: MongoSettings, in middleware/core.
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

    @Produces
    public MongoDatabase database() {
        return client.getDatabase(dbName);
    }

    @PreDestroy
    void close() {
        if (client != null) {
            client.close();
        }
    }
}
