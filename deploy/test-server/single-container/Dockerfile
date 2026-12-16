ARG LEGACY_IMAGE=python:3.14-slim
ARG JAVA_IMAGE=eclipse-temurin:21-jre-noble
FROM ${JAVA_IMAGE} AS common_java
FROM ${LEGACY_IMAGE}
LABEL group.cyt.common.combined=true
RUN sed -i 's|http://deb.debian.org/|https://deb.debian.org/|g' /etc/apt/sources.list.d/debian.sources \
 && apt-get -o Acquire::Retries=2 -o APT::Update::Error-Mode=any update \
 && apt-get install -y --no-install-recommends libfontconfig1 libfreetype6 ffmpeg \
 && rm -rf /var/lib/apt/lists/*
COPY --from=common_java /opt/java/openjdk /opt/java/openjdk
RUN /opt/java/openjdk/bin/java -version && ffmpeg -version
COPY --from=common_java /app/app.jar /app/app.jar
COPY run-common.py /usr/local/bin/run-common.py
ENV JAVA_HOME=/opt/java/openjdk
EXPOSE 8189
ENTRYPOINT ["python", "/usr/local/bin/run-common.py"]
CMD []
