# ImgSync relay — stdlib only, so there is nothing to install.
FROM python:3.12-alpine

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    IMGSYNC_DATA=/data \
    IMGSYNC_HOST=0.0.0.0 \
    IMGSYNC_PORT=8730

# Unprivileged user owning the data directory.
RUN addgroup -S imgsync && adduser -S -G imgsync -D -H -h /data -s /sbin/nologin imgsync \
    && mkdir -p /data && chown imgsync:imgsync /data

WORKDIR /app
COPY --chown=imgsync:imgsync imgsyncd.py gphotos.py gphotos_auth.py /app/

USER imgsync
VOLUME ["/data"]
EXPOSE 8730

ENTRYPOINT ["python3", "/app/imgsyncd.py"]
