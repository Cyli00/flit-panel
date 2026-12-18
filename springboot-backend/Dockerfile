FROM maven:3.10.3-eclipse-temurin-25@sha256:76d19431f9ac48f100fc7b0ba10590c643816dfbe302edc8edeca954c4772cbd AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN timeout 900 mvn -B -ntp clean package -DskipTests

FROM eclipse-temurin:25.0.5.1_2-jre-noble@sha256:4d4dcd22a86e89648ddee73ca484ae307df38d26c33a7475fe0b0458d2da2c0e
WORKDIR /app
ENV JAVA_OPTS="-Xmx512m -Xms256m -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
ENV LANG=C.UTF-8
RUN command -v bash && fc-list | grep -q DejaVu

COPY --from=build /app/target/admin-0.0.1-SNAPSHOT.jar app.jar
COPY healthcheck.sh /app/healthcheck.sh
EXPOSE 6365 6367 6368

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
