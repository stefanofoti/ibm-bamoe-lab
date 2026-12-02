# syntax=docker/dockerfile:1

# Stage 1: the BAMOE 9.7.0 Maven repository, published by IBM as an image (static files served by httpd).
FROM quay.io/bamoe/maven-repository:9.7.0-ibm-0004 AS bamoe-repo

# Stage 2: build the application. BAMOE artifacts come from the files copied from stage 1,
# everything else from Maven Central.
FROM maven:3.9-eclipse-temurin-21 AS build
COPY --from=bamoe-repo /var/www/html /opt/bamoe-repo
COPY <<EOF /root/.m2/settings.xml
<settings>
  <profiles>
    <profile>
      <id>bamoe</id>
      <repositories>
        <repository><id>bamoe</id><url>file:///opt/bamoe-repo</url></repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository><id>bamoe</id><url>file:///opt/bamoe-repo</url></pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles><activeProfile>bamoe</activeProfile></activeProfiles>
</settings>
EOF
WORKDIR /build
COPY pom.xml .
COPY src src
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -q package -DskipTests && cp target/signal-reproducer-fixed-*.jar /app.jar

# Stage 3: runtime
FROM eclipse-temurin:21-jre
COPY --from=build /app.jar /app/app.jar
EXPOSE 8088
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
