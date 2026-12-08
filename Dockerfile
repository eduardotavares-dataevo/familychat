FROM python:3.11-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 FAMILYCHAT_DB=/data/chat.sqlite3 FAMILYCHAT_APK=/app/familychat.apk
WORKDIR /app
RUN pip install --no-cache-dir pywebpush==2.5.0
RUN mkdir /data && chown 10001:10001 /data
COPY server/server.py /app/server.py
COPY server/backup.py /app/backup.py
COPY server/web /app/web
COPY release/familychat.apk /app/familychat.apk
USER 10001:10001
EXPOSE 7861
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s CMD ["python","-c","import urllib.request; urllib.request.urlopen('http://127.0.0.1:7861/health', timeout=3).close()"]
CMD ["python","/app/server.py","serve","--host","0.0.0.0"]
