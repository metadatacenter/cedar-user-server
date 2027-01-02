# CEDAR User Server

Deployable Dropwizard application module for `cedar-user-server`.

For normal development, start the service with `cedarcli native start microservice user`
(or `cedarcli native start all`). To launch the shaded JAR directly with Java 21 and the CEDAR
native profile loaded:

```bash
java \
  -jar "$CEDAR_HOME/cedar-user-server/cedar-user-server-application/target/cedar-user-server-application-*.jar" \
  server \
  "$CEDAR_HOME/cedar-user-server/cedar-user-server-application/src/main/resources/config.yml"
```

Default local ports:

- Application: `http://127.0.0.1:9005/`
- Admin (health check at `/healthcheck`): `http://127.0.0.1:9105/`

See the [CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md)
for full setup, build, and runtime instructions.
