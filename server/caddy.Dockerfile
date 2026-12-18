# TLS front end for the relay. The Caddyfile is baked into the image so the
# container needs no bind mount from the host (a mount from a mode-700 home
# directory or an SELinux-labelled path is unreadable inside the container).
FROM caddy:2-alpine

COPY Caddyfile.docker /etc/caddy/Caddyfile
