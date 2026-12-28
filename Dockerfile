# Browser relay (Node): built here so one release image carries both services.
FROM node:24-slim AS relay
WORKDIR /relay
COPY browser-relay/package.json browser-relay/package-lock.json ./
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY browser-relay/tsconfig.json browser-relay/tsconfig.build.json ./
COPY browser-relay/src src
RUN npx tsc -p tsconfig.build.json && npm prune --omit=dev --no-audit --no-fund && rm -rf src tsconfig*.json

# The extension members load unpacked; served for download by the relay.
FROM node:24-slim AS extension
COPY browser-extension /extension

FROM eclipse-temurin:26-jre
WORKDIR /app
COPY --from=relay /usr/local/bin/node /usr/local/bin/node
COPY --from=relay /relay /relay
COPY --from=extension /extension /relay/extension
COPY target/subscription-meter-0.1.0.jar /app/app.jar
USER 10001:10001
EXPOSE 8180
# G1 is explicit: in a small container Java picks the serial collector, whose full collections stopped every stream for
# seconds. Request bodies are often near 1 MB; 8 MB regions keep most of them out of G1's large-object path. The heap is
# 40% of a 3 GiB container: load tests needed about 500 MB outside it.
ENTRYPOINT ["java", "-XX:+UseG1GC", "-XX:G1HeapRegionSize=8m", "-XX:MaxRAMPercentage=40", "-jar", "/app/app.jar"]
