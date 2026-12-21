package com.example.aspectedge

object OptimizedScripts {

    const val START_PATH = "/data/local/tmp/ae_rf_start.sh"
    const val STOP_PATH = "/data/local/tmp/ae_rf_stop.sh"
    const val BACKUP_PATH = "/data/local/tmp/ae_refresh_backup.env"
    const val PIDFILE_PATH = "/data/local/tmp/ae_rf_daemon.pid"

    val START_SCRIPT = """
#!/system/bin/sh
BACKUP="$BACKUP_PATH"
LOCK="/data/local/tmp/ae_rf_chk.lock"
PIDFILE="$PIDFILE_PATH"
TSM_PID_CACHE="/data/local/tmp/ae_tsm.pid"
HRR="/proc/HighReportRate"

if command -v cmd >/dev/null 2>&1; then
  s_get() { cmd settings get "${'$'}1" "${'$'}2" 2>/dev/null; }
  s_put() { cmd settings put "${'$'}1" "${'$'}2" "${'$'}3" 2>/dev/null; }
else
  s_get() { settings get "${'$'}1" "${'$'}2" 2>/dev/null; }
  s_put() { settings put "${'$'}1" "${'$'}2" "${'$'}3" 2>/dev/null; }
fi

sanitize_num() {
  V=${'$'}(printf "%s" "${'$'}1" | tr -d "\r\n\t ")
  case "${'$'}V" in
    ""|.|null|*[!0-9.]*) echo "null" ;;
    *) echo "${'$'}V" ;;
  esac
}

is_proc_match() {
  [ -n "${'$'}1" ] && [ "${'$'}1" != "0" ] && [ -r "/proc/${'$'}1/cmdline" ] || return 1
  CMD=${'$'}(tr "\0" " " < "/proc/${'$'}1/cmdline" 2>/dev/null)
  case "${'$'}CMD" in
    *"${'$'}2"*) return 0 ;;
    *) return 1 ;;
  esac
}

# 1. 首次启动时原子备份全部 4 个刷新率设置
if [ ! -f "${'$'}BACKUP" ]; then
  U_RATE=${'$'}(sanitize_num "${'$'}(s_get system user_refresh_rate)")
  Z_RATE=${'$'}(sanitize_num "${'$'}(s_get secure zui_refresh_rate)")
  MIN_RATE=${'$'}(sanitize_num "${'$'}(s_get system min_refresh_rate)")
  PEAK_RATE=${'$'}(sanitize_num "${'$'}(s_get system peak_refresh_rate)")
  {
    echo "U_RATE=${'$'}U_RATE"
    echo "Z_RATE=${'$'}Z_RATE"
    echo "MIN_RATE=${'$'}MIN_RATE"
    echo "PEAK_RATE=${'$'}PEAK_RATE"
  } > "${'$'}BACKUP.tmp" && mv -f "${'$'}BACKUP.tmp" "${'$'}BACKUP"
fi

# 2. 锁定 ZUXOS 档位与标准刷新率上下限为 120Hz，并开启高触控采样率
s_put system user_refresh_rate 120
s_put secure zui_refresh_rate 120
s_put system min_refresh_rate 120.0
s_put system peak_refresh_rate 120.0

if [ -e "${'$'}HRR" ]; then
  chmod 660 "${'$'}HRR" 2>/dev/null
  echo 1 > "${'$'}HRR" 2>/dev/null
fi

# 3. 幂等检查：核验 cmdline 确认现有守护健康存活，避免误杀或重复拉起
if [ -f "${'$'}PIDFILE" ]; then
  read -r OLD_SH OLD_LC OLD_FIFO < "${'$'}PIDFILE" 2>/dev/null
  if is_proc_match "${'$'}OLD_SH" "AE_RF_DAEMON" \
     && is_proc_match "${'$'}OLD_LC" "logcat"; then
    exit 0
  fi
  is_proc_match "${'$'}OLD_LC" "logcat" && kill "${'$'}OLD_LC" 2>/dev/null
  is_proc_match "${'$'}OLD_SH" "AE_RF_DAEMON" && kill "${'$'}OLD_SH" 2>/dev/null
  [ -n "${'$'}OLD_FIFO" ] && rm -f "${'$'}OLD_FIFO"
  rm -f "${'$'}PIDFILE"
fi
rmdir "${'$'}LOCK" 2>/dev/null

# 4. 校验 boot_id 后复用缓存的 TouchscreenServiceManager PID，跨重启自动刷新
BOOT_ID=${'$'}(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
PID_OPT=""
if [ -f "${'$'}TSM_PID_CACHE" ]; then
  read -r CACHED_BOOT CACHED_PID < "${'$'}TSM_PID_CACHE" 2>/dev/null
  case "${'$'}CACHED_PID" in
    ""|*[!0-9]*) ;;
    *)
      if [ "${'$'}CACHED_BOOT" = "${'$'}BOOT_ID" ] && [ -d "/proc/${'$'}CACHED_PID" ]; then
        PID_OPT="--pid=${'$'}CACHED_PID"
      fi
      ;;
  esac
fi

if [ -z "${'$'}PID_OPT" ]; then
  set -- ${'$'}(logcat -d -v threadtime -s TouchscreenServiceManager 2>/dev/null | tail -n 1)
  case "${'$'}3" in
    ""|*[!0-9]*) ;;
    *)
      if [ -d "/proc/${'$'}3" ]; then
        PID_OPT="--pid=${'$'}3"
        echo "${'$'}BOOT_ID ${'$'}3" > "${'$'}TSM_PID_CACHE.tmp" && mv -f "${'$'}TSM_PID_CACHE.tmp" "${'$'}TSM_PID_CACHE"
      fi
      ;;
  esac
fi

# 5. 从当前时刻以 -v raw 轻量化监听，独立 FIFO + 精确 cmdline 标记防退出竞态
NOW=${'$'}(date "+%m-%d %H:%M:%S.000" 2>/dev/null)

nohup sh -c '
PID_OPT="${'$'}1"
BACKUP="${'$'}2"
LOCK="${'$'}3"
PIDFILE="${'$'}4"
HRR="${'$'}5"
NOW="${'$'}6"
FIFO="/data/local/tmp/ae_rf_${'$'}${'$'}.fifo"
LC_PID=0

if command -v cmd >/dev/null 2>&1; then
  s_get() { cmd settings get "${'$'}1" "${'$'}2" 2>/dev/null; }
  s_put() { cmd settings put "${'$'}1" "${'$'}2" "${'$'}3" 2>/dev/null; }
else
  s_get() { settings get "${'$'}1" "${'$'}2" 2>/dev/null; }
  s_put() { settings put "${'$'}1" "${'$'}2" "${'$'}3" 2>/dev/null; }
fi

is_proc_match() {
  [ -n "${'$'}1" ] && [ "${'$'}1" != "0" ] && [ -r "/proc/${'$'}1/cmdline" ] || return 1
  CMD=${'$'}(tr "\0" " " < "/proc/${'$'}1/cmdline" 2>/dev/null)
  case "${'$'}CMD" in
    *"${'$'}2"*) return 0 ;;
    *) return 1 ;;
  esac
}

ensure_120() {
  V=${'$'}(printf "%s" "${'$'}(s_get system "${'$'}1")" | tr -d "\r\n\t ")
  case "${'$'}V" in
    120|120.0) ;;
    *) s_put system "${'$'}1" 120.0 ;;
  esac
}

cleanup() {
  is_proc_match "${'$'}LC_PID" "logcat" && kill "${'$'}LC_PID" 2>/dev/null
  rm -f "${'$'}FIFO"
  if [ -f "${'$'}PIDFILE" ]; then
    read -r CUR_SH _ _ < "${'$'}PIDFILE" 2>/dev/null
    if [ "${'$'}CUR_SH" = "${'$'}${'$'}" ]; then
      rm -f "${'$'}PIDFILE"
      rmdir "${'$'}LOCK" 2>/dev/null
    fi
  fi
  exit 0
}

handle_line() {
  case "${'$'}1" in
    *"setHighReportRate by aidl to = 0"*|*"setEdgeInhibition by aidl to = 0"*)
      [ -e "${'$'}HRR" ] && echo 1 > "${'$'}HRR" 2>/dev/null
      ;;
  esac
  case "${'$'}1" in
    *"setHighReportRate by aidl"*|*"setEdgeInhibition by aidl"*)
      if mkdir "${'$'}LOCK" 2>/dev/null; then
        (
          sleep 1
          [ -f "${'$'}BACKUP" ] && [ -f "${'$'}PIDFILE" ] || { rmdir "${'$'}LOCK" 2>/dev/null; exit 0; }
          ensure_120 peak_refresh_rate
          ensure_120 min_refresh_rate
          sleep 2
          [ -f "${'$'}BACKUP" ] && [ -f "${'$'}PIDFILE" ] || { rmdir "${'$'}LOCK" 2>/dev/null; exit 0; }
          ensure_120 peak_refresh_rate
          ensure_120 min_refresh_rate
          rmdir "${'$'}LOCK" 2>/dev/null
        ) </dev/null >/dev/null 2>&1 &
      fi
      ;;
  esac
}

trap cleanup TERM INT EXIT

rm -f "${'$'}FIFO"
if mkfifo "${'$'}FIFO" 2>/dev/null; then
  if [ -n "${'$'}NOW" ]; then
    logcat -T "${'$'}NOW" ${'$'}PID_OPT -v raw -s TouchscreenServiceManager > "${'$'}FIFO" 2>/dev/null &
  else
    logcat -T 1 ${'$'}PID_OPT -v raw -s TouchscreenServiceManager > "${'$'}FIFO" 2>/dev/null &
  fi
  LC_PID=${'$'}!
  echo "${'$'}${'$'} ${'$'}LC_PID ${'$'}FIFO" > "${'$'}PIDFILE.tmp" && mv -f "${'$'}PIDFILE.tmp" "${'$'}PIDFILE"
  while read -r line; do
    handle_line "${'$'}line"
  done < "${'$'}FIFO"
else
  echo "${'$'}${'$'} 0 none" > "${'$'}PIDFILE.tmp" && mv -f "${'$'}PIDFILE.tmp" "${'$'}PIDFILE"
  if [ -n "${'$'}NOW" ]; then
    logcat -T "${'$'}NOW" ${'$'}PID_OPT -v raw -s TouchscreenServiceManager 2>/dev/null
  else
    logcat -T 1 ${'$'}PID_OPT -v raw -s TouchscreenServiceManager 2>/dev/null
  fi | while read -r line; do
    handle_line "${'$'}line"
  done
fi
' AE_RF_DAEMON "${'$'}PID_OPT" "${'$'}BACKUP" "${'$'}LOCK" "${'$'}PIDFILE" "${'$'}HRR" "${'$'}NOW" </dev/null >/dev/null 2>&1 &
exit 0
""".trimIndent() + "\n"

    val STOP_SCRIPT = """
#!/system/bin/sh
BACKUP="$BACKUP_PATH"
LOCK="/data/local/tmp/ae_rf_chk.lock"
PIDFILE="$PIDFILE_PATH"
HRR="/proc/HighReportRate"

if command -v cmd >/dev/null 2>&1; then
  s_put() { cmd settings put "${'$'}1" "${'$'}2" "${'$'}3" 2>/dev/null; }
  s_del() { cmd settings delete "${'$'}1" "${'$'}2" 2>/dev/null; }
else
  s_put() { settings put "${'$'}1" "${'$'}2" "${'$'}3" 2>/dev/null; }
  s_del() { settings delete "${'$'}1" "${'$'}2" 2>/dev/null; }
fi

is_proc_match() {
  [ -n "${'$'}1" ] && [ "${'$'}1" != "0" ] && [ -r "/proc/${'$'}1/cmdline" ] || return 1
  CMD=${'$'}(tr "\0" " " < "/proc/${'$'}1/cmdline" 2>/dev/null)
  case "${'$'}CMD" in
    *"${'$'}2"*) return 0 ;;
    *) return 1 ;;
  esac
}

restore_key() {
  NS="${'$'}1"
  KEY="${'$'}2"
  VAL="${'$'}3"
  if [ -n "${'$'}VAL" ] && [ "${'$'}VAL" != "null" ]; then
    s_put "${'$'}NS" "${'$'}KEY" "${'$'}VAL"
  else
    s_del "${'$'}NS" "${'$'}KEY"
  fi
}

# 1. 先移除 PIDFILE 通知在途防抖子进程退出，再经 cmdline 核验后精准终止守护与 logcat
if [ -f "${'$'}PIDFILE" ]; then
  read -r OLD_SH OLD_LC OLD_FIFO < "${'$'}PIDFILE" 2>/dev/null
  rm -f "${'$'}PIDFILE"
  is_proc_match "${'$'}OLD_LC" "logcat" && kill "${'$'}OLD_LC" 2>/dev/null
  is_proc_match "${'$'}OLD_SH" "AE_RF_DAEMON" && kill "${'$'}OLD_SH" 2>/dev/null
  [ -n "${'$'}OLD_FIFO" ] && [ "${'$'}OLD_FIFO" != "none" ] && rm -f "${'$'}OLD_FIFO"
fi
rm -f /data/local/tmp/ae_rf_*.fifo 2>/dev/null
rmdir "${'$'}LOCK" 2>/dev/null

# 2. 按备份完整还原全部 4 个刷新率档位与上下限
if [ -f "${'$'}BACKUP" ]; then
  U_RATE="null"
  Z_RATE="null"
  MIN_RATE="null"
  PEAK_RATE="null"
  . "${'$'}BACKUP"
  rm -f "${'$'}BACKUP"
  restore_key system user_refresh_rate "${'$'}U_RATE"
  restore_key secure zui_refresh_rate "${'$'}Z_RATE"
  restore_key system min_refresh_rate "${'$'}MIN_RATE"
  restore_key system peak_refresh_rate "${'$'}PEAK_RATE"
else
  s_del system min_refresh_rate
  s_del system peak_refresh_rate
fi

# 3. 恢复原厂默认触控采样率
if [ -e "${'$'}HRR" ]; then
  chmod 660 "${'$'}HRR" 2>/dev/null
  echo 0 > "${'$'}HRR" 2>/dev/null
fi
exit 0
""".trimIndent() + "\n"
}
