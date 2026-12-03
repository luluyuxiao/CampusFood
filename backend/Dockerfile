ARG BACKEND_ARTIFACT_STAGE=source-build

FROM maven:3.9-eclipse-temurin-21 AS source-build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2/repository mvn -B -ntp -Dmaven.test.skip=true package

FROM scratch AS local-jar
COPY target/campusfood.jar /src/target/campusfood.jar

FROM ${BACKEND_ARTIFACT_STAGE} AS artifact

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=artifact /src/target/campusfood.jar ./campusfood.jar
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/campusfood.jar"]
