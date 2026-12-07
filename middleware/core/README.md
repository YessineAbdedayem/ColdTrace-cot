# ColdTrace core

Code that **both** services need, written once. It is a plain Java library (`coldtrace-core.jar`, no CDI beans), built
by the parent POM (`middleware/pom.xml`) before the two applications. Each WAR bundles it in `WEB-INF/lib`.

| Class | What | Used by |
|---|---|---|
| `core.token.Jwt` | The token format (JWT, RS256 only): `sign` and `verify` (signature, algorithm, dates, issuer, audience), and the issuer and audience names | iam signs and checks, api checks |
| `core.token.Pem` | RSA keys as PEM text | iam writes its key pair and serves the public key, api reads it back |
| `core.db.MongoSettings` | Where the database is (`MONGO_URI`), and a log line that never shows the password | the MongoDB producers of api and iam |

Each service keeps what is its own: the API its ingestion, alerts and REST resources; the IAM its users, passwords
and key files.

```bash
mvn -f middleware/pom.xml package               # core, then iam and api, with all unit tests
mvn -f middleware/pom.xml -pl core test         # the tests of this module only
```
