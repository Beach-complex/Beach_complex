FROM eclipse-temurin:21-jdk AS build
WORKDIR /code
COPY gradlew gradle.properties build.gradle settings.gradle ./
COPY gradle/ gradle/
COPY src/main/ src/main/
COPY src/lab/ src/lab/
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --max-workers=4 labJar

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /code/build/libs/beach-infra-lab.jar app.jar
USER 10001:10001
EXPOSE 8080 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-XX:ActiveProcessorCount=2", "-jar", "app.jar", "--spring.profiles.active=lab"]
