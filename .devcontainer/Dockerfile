FROM mcr.microsoft.com/devcontainers/java:3-21-trixie
RUN apt-get update \
 && apt-get install -y --no-install-recommends maven postgresql postgresql-client python3 python3-cryptography \
 && rm -rf /var/lib/apt/lists/*
