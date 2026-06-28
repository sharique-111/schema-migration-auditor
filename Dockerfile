# Build stage — compile the Java app
FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /app

# Copy Gradle wrapper and build files first (Docker caching — only re-downloads deps if these change)
COPY gradlew .
COPY gradle/ gradle/
COPY build.gradle .
COPY settings.gradle .

# Download dependencies (cached layer)
RUN chmod +x ./gradlew && ./gradlew dependencies --no-daemon 2>/dev/null || true

# Copy source and build
COPY src/ src/
RUN ./gradlew bootJar --no-daemon -x test

# Run stage — minimal image, no JDK overhead
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

# Copy only the built JAR
COPY --from=build /app/build/libs/*.jar app.jar

# Expose the port the app listens on
EXPOSE 8069

# Run the app
ENTRYPOINT ["java", "-jar", "app.jar"]