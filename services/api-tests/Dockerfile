FROM eclipse-temurin:21-jre-alpine
ARG SERVICE
WORKDIR /app
COPY services/${SERVICE}/target/${SERVICE}-*.jar app.jar
RUN printf '%s\n' 'networkaddress.cache.ttl=1' 'networkaddress.cache.negative.ttl=0' > /app/dns.security
ENV JAVA_TOOL_OPTIONS="-Xmx192m -XX:MaxMetaspaceSize=160m -XX:ActiveProcessorCount=2 -Djava.security.properties=/app/dns.security"
ENTRYPOINT ["java", "-jar", "app.jar"]
