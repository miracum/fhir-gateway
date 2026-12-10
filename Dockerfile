# the build output is platform-independent, so always build natively instead of under emulation
FROM --platform=$BUILDPLATFORM docker.io/library/gradle:9.6.0-jdk25@sha256:e3905233ae349e72016daf8a0e19f085a1dd89ded8ec88b3d8335d3fd0b350f4 AS build
SHELL ["/bin/bash", "-eo", "pipefail", "-c"]
WORKDIR /home/gradle/project

COPY . .

# the e2e tests (`gradle e2eTest`) are not part of `build`: they need Docker and run separately in CI
RUN --mount=type=cache,target=/home/gradle/.gradle/caches <<EOF
gradle --no-daemon --console=plain build jacocoTestReport
java -Djarmode=tools -jar build/libs/fhirgateway-*.jar extract --layers --launcher --destination extracted
EOF

FROM scratch AS test
WORKDIR /test
COPY --from=build /home/gradle/project/build/reports/ .
ENTRYPOINT [ "true" ]

FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca
WORKDIR /opt/fhir-gateway
USER 65532:65532
ENV SPRING_PROFILES_ACTIVE="prod"

COPY --from=build /home/gradle/project/extracted/dependencies/ ./
COPY --from=build /home/gradle/project/extracted/spring-boot-loader/ ./
COPY --from=build /home/gradle/project/extracted/snapshot-dependencies/ ./
COPY --from=build /home/gradle/project/extracted/application/ ./

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "org.springframework.boot.loader.launch.JarLauncher"]
