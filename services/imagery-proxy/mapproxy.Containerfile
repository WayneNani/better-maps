# MapProxy for the better-maps imagery proxy: the official image plus gunicorn as WSGI server (gunicorn writes no
# access log unless asked to, so tile coordinates are not logged).
#
# Build: podman build --build-arg MAPPROXY_VERSION=8.1.1 -t localhost/bettermaps-mapproxy -f mapproxy.Containerfile .
ARG MAPPROXY_VERSION=8.1.1
FROM ghcr.io/mapproxy/mapproxy/mapproxy:${MAPPROXY_VERSION}
RUN pip install --user --no-cache-dir --disable-pip-version-check gunicorn==23.0.0
WORKDIR /mapproxy
EXPOSE 8080
# 2 processes x 8 threads, more than the gateway lets through (12 renderings); per state server MapProxy allows 4.
CMD ["gunicorn", "--bind", "0.0.0.0:8080", "--workers", "2", "--threads", "8", "--worker-class", "gthread", \
     "--worker-tmp-dir", "/dev/shm", "--timeout", "60", "--graceful-timeout", "10", "--log-level", "warning", \
     "app:application"]
