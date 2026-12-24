#!/bin/bash
# Railway start script for Teedy: sizes Java to the service's memory, lets railway.Boot check
# the variables and wait for Postgres (it shows a page saying what to fix), then keeps Teedy
# running.
set -u
log() { echo "railway: $*"; }
is_number() { case "$1" in '' | *[!0-9]*) return 1 ;; *) return 0 ;; esac; }

is_number "${PORT:-}" || export PORT=8080

# An empty variable means "not set".
for name in ${!DOCS_@} DATABASE_POOL_SIZE TEEDY_HEAP_MB TEEDY_OCR_FILES; do
	[ -n "${!name:-}" ] || unset "$name"
done

# Memory this service may use, in MB. A replica runs either as a container, where the cgroup
# holds the limit, or as a small VM that boots with about half its limit and whose cgroup file
# is missing on some boots (measured on 2026-11-29). So: the cgroup limit when there is one,
# otherwise the RAM of the machine, with anything under 900 MB counted as the smallest size,
# because it can be a 0.5 GB or a 1 GB service.
limit=$(cat /sys/fs/cgroup/memory.max 2>/dev/null || echo max)
is_number "$limit" && cgroup=$((limit / 1048576)) || cgroup=0
ram=$(awk '/^MemTotal:/ { print int($2 / 1024) }' /proc/meminfo)
if [ "$cgroup" -gt 0 ] && [ "$cgroup" -le $((ram * 3)) ]; then mem=$cgroup
elif [ "$ram" -lt 900 ]; then mem=476
else mem=$ram; fi

# The heap leaves room for Java itself (about 170 MB) and for Tesseract, which reads one page
# at a time outside the heap (up to about 150 MB for each file being read). Java keeps what it
# once took, and that is billed, so a service without a limit gets no more than the work needs.
lean= # on the smallest size, Java compiles more simply: about 60 MB less at its peak
if [ "$mem" -lt 700 ]; then heap=176 files=1 lean=-XX:TieredStopAtLevel=1
elif [ "$mem" -lt 1500 ]; then heap=448 files=1
else heap=640 files=2; fi
is_number "${TEEDY_HEAP_MB:-}" && [ "$TEEDY_HEAP_MB" -ge 128 ] && heap=$TEEDY_HEAP_MB
is_number "${TEEDY_OCR_FILES:-}" && [ "$TEEDY_OCR_FILES" -ge 1 ] && files=$TEEDY_OCR_FILES
cpus=$(nproc)
[ "$cpus" -gt 4 ] && cpus=4
log "memory limit $mem MB (cgroup $cgroup, RAM $ram): heap $heap MB, text recognition of $files file(s) at a time"

# One thread per Tesseract, and few malloc arenas: both save memory.
export OMP_THREAD_LIMIT=1 MALLOC_ARENA_MAX=2

child=
stop() {
	trap '' TERM INT
	# Teedy finishes the files it is reading and closes the search index.
	[ -n "$child" ] && kill -TERM "$child" 2>/dev/null && wait "$child"
	log "stopped"
	exit 0
}
trap stop TERM INT
run() {
	"$@" &
	child=$!
	wait "$child"
	code=$?
	child=
	return "$code"
}
boot() {
	run java -Xmx32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8 \
		-cp "/app/teedy/WEB-INF/classes:$(echo /app/teedy/WEB-INF/lib/postgresql-*.jar)" railway.Boot "$@"
}

cd /app || exit 1
failed=0
while :; do
	boot || { log "the checks ended with code $?"; sleep 5; continue; }
	started=$SECONDS
	run java $lean ${TEEDY_JAVA_OPTIONS:-} -Xms64m "-Xmx${heap}m" -XX:+UseSerialGC -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 \
		"-XX:ActiveProcessorCount=$cpus" -XX:ReservedCodeCacheSize=80m -XX:MaxDirectMemorySize=64m \
		-Dfile.encoding=UTF-8 -Djava.awt.headless=true "-Drailway.ocr=$files" \
		-jar /opt/jetty/start.jar "jetty.http.port=$PORT" \
		jetty.httpConfig.sendServerVersion=false
	code=$?
	[ $((SECONDS - started)) -gt 300 ] && failed=0
	failed=$((failed + 1))
	log "Teedy ended with code $code$([ "$code" = 137 ] && echo ' (killed, usually for using too much memory)'); starting it again"
	if [ "$failed" -ge 3 ]; then
		boot "it stopped three times" "The deploy logs say why. If a line says it was killed, give the service more memory (Settings, Resource limits).
Teedy is tried again every ten minutes, or at once when you redeploy."
		failed=0
	fi
	sleep 3
done
