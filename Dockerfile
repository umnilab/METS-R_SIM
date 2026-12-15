# Build with ./mvnw clean verify before building this image.
FROM eclipse-temurin:25-jre
LABEL org.opencontainers.image.title="METS-R SIM" \
      org.opencontainers.image.source="https://github.com/umnilab/METS-R_SIM"
WORKDIR /home/test
RUN chown 10001:10001 /home/test
COPY METS_R/target/lib/*.jar /opt/metsr/lib/
COPY METS_R/target/mets-r.jar /opt/metsr/mets-r.jar
COPY METS_R/target/legal/ /opt/metsr/legal/
USER 10001:10001
CMD ["java", "-jar", "/opt/metsr/mets-r.jar"]
