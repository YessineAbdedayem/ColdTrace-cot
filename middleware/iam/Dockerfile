# Development only: this service alone in its own WildFly. Build context: middleware/ (the parent POM and core),
#   cd middleware && docker build -f iam/Dockerfile -t coldtrace-iam .
# Stage 1: build the WAR (tests run here too)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./pom.xml
COPY core/pom.xml ./core/pom.xml
COPY core/src ./core/src
COPY iam/pom.xml ./iam/pom.xml
COPY iam/src ./iam/src
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl iam -am package

# Stage 2: WildFly 42 (Jakarta EE 11) on JDK 21, same as the API
FROM quay.io/wildfly/wildfly:42.0.0.Final-jdk21
# Jakarta Security with our own mechanism: WildFly must trust the caller it logs in, not look it up again
# in its own user files (integrated JASPI off for the "other" application security domain).
RUN /opt/jboss/wildfly/bin/jboss-cli.sh --commands="embed-server --std-out=discard,\
/subsystem=undertow/application-security-domain=other:write-attribute(name=integrated-jaspi,value=false),\
stop-embedded-server" \
 && rm -rf /opt/jboss/wildfly/standalone/configuration/standalone_xml_history
COPY --from=build /build/iam/target/coldtrace-iam.war /opt/jboss/wildfly/standalone/deployments/ROOT.war
# the signing keys live here (a Docker volume)
USER root
RUN mkdir -p /keys && chown jboss:jboss /keys
USER jboss
EXPOSE 8080
