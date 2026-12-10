# ===== Stage 1: Maven Build =====
FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build

COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q clean package -DskipTests

# ===== Stage 2: Lightweight Runtime (2C4G Cloud Friendly) =====
FROM eclipse-temurin:17-jre-noble
WORKDIR /app

ENV TZ=Asia/Shanghai \
    JAVA_OPTS="-Xms192m -Xmx384m -XX:+UseG1GC"

COPY --from=builder /build/target/*.jar /app/app.jar

EXPOSE 8080
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
