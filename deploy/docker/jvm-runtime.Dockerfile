# CI 에서 미리 빌드한 Spring Boot JAR 를 담는 런타임 전용 이미지.
# JAR 는 CPU 아키텍처와 무관하므로 x86 러너에서 한 번만 빌드하고,
# arm64 이미지는 QEMU 에서 COPY 만 수행해 빌드 시간을 줄인다.
FROM eclipse-temurin:17-jre-jammy

ARG JAR_FILE

RUN useradd -r -s /bin/false appuser

WORKDIR /app

COPY ${JAR_FILE} app.jar

USER appuser

ENTRYPOINT ["java", "-jar", "app.jar"]
