// Node-RED settings for the ColdTrace sensor simulator (replaces the former Node service).
// The HTTP nodes that make up the fault-control API are served on PORT, so the backend can keep
// reaching it at SIM_CONTROL_URL (http://simulator:4000). State is kept in memory only: the
// simulator is a disposable test/dev fixture and does not need to survive a restart.

module.exports = {
    flowFile: "flows.json",
    flowFilePretty: true,
    credentialSecret: false,

    // GET /sensors, POST /faults and POST /faults/clear are served here.
    uiPort: process.env.PORT || 4000,

    contextStorage: {
        default: { module: "memory" }
    },

    logging: {
        console: { level: "info", metrics: false, audit: false }
    },

    editorTheme: { projects: { enabled: false } }
};
