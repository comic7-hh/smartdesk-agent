# ===== Stage 1: Maven Build (阿里云镜像加速) =====
FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build

COPY maven-settings.xml /root/.m2/settings.xml
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q clean package -DskipTests

# ===== Stage 2: Lightweight Runtime (2C4G Cloud Friendly) =====
FROM eclipse-temurin:17-jre-noble
WORKDIR /app

ENV TZ=Asia/Shanghai \
    SERVER_PORT=7777 \
    JAVA_OPTS="-Xms192m -Xmx384m -XX:+UseG1GC"

COPY --from=builder /build/target/*.jar /app/app.jar

EXPOSE 7777
HEALTHCHECK --interval=15s --timeout=5s --start-period=25s --retries=5 \
  CMD curl -fsS http://localhost:7777/api/health || exit 1

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
