# The wrapper pins the same Maven version the local build and CI use.
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /build
COPY mvnw ./
COPY .mvn ./.mvn
COPY pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -ntp -q dependency:go-offline
COPY src ./src
RUN ./mvnw -B -ntp -q -DskipTests package

# Alpine runtime keeps the image free of an apt layer; busybox wget serves the health probe.
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /build/target/delivery-0.0.1-SNAPSHOT.jar /app/app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
