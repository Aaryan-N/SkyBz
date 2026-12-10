# The SkyBz Discord bot. Built and run by docker-compose.yml next to the backend.
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
RUN useradd --system --uid 10001 skybz && mkdir /data && chown skybz /data
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY skybz_bot ./skybz_bot
USER skybz
VOLUME /data
CMD ["python", "-m", "skybz_bot"]
