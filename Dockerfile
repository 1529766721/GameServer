FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY engine engine
COPY server server
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/server/target/server-1.0.jar /app/arena.jar
USER 10001
ENV BIND=0.0.0.0
EXPOSE 8080 9090
ENTRYPOINT ["java","-jar","/app/arena.jar"]
