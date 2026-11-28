FROM eclipse-temurin:21.0.6_7-jdk-alpine AS builder
WORKDIR /workspace

COPY gradlew gradlew
COPY gradle gradle
COPY settings.gradle build.gradle ./
COPY paymesh-contracts paymesh-contracts
COPY ledger-service ledger-service

RUN --mount=type=cache,target=/root/.gradle \
    chmod +x gradlew && ./gradlew :ledger-service:bootJar -x test --no-daemon

FROM eclipse-temurin:21.0.6_7-jre-alpine
WORKDIR /app

RUN addgroup -S paymesh && adduser -S paymesh -G paymesh
COPY --from=builder /workspace/ledger-service/build/libs/ledger-service-*.jar /app/ledger-service.jar
RUN chown -R paymesh:paymesh /app

USER paymesh
EXPOSE 8081

ENTRYPOINT ["java", "-jar", "/app/ledger-service.jar"]
