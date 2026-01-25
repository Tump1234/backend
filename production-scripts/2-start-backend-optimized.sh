#!/bin/bash
# Optimized startup script for production backend

echo "🚀 Starting backend with optimized settings..."

# Create logs directory if it doesn't exist
mkdir -p /opt/backend/logs

# Start with optimized JVM flags
nohup java \
  -Xms1G \
  -Xmx2G \
  -XX:+UseG1GC \
  -XX:MaxGCPauseMillis=100 \
  -XX:+UseStringDeduplication \
  -Dquarkus.http.io-threads=4 \
  -Dquarkus.vertx.worker-pool-size=20 \
  -Dquarkus.log.level=INFO \
  -jar /opt/backend/app.jar \
  > /opt/backend/logs/app.log 2>&1 &

# Save PID
echo $! > /opt/backend/app.pid

sleep 3
echo "✅ Backend started with PID: $(cat /opt/backend/app.pid)"
echo "📝 Logs: tail -f /opt/backend/logs/app.log"
