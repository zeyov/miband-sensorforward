import interconnect from '@system.interconnect'
import { buildEvent, buildFrame, buildHello, parseCommand } from './protocol'

const MAX_INFLIGHT = 3
const SEND_TIMEOUT_MS = 700
const MAX_QUEUE = 12
const POLL_MS = 2000

export function createBridge(handlers) {
  const cb = handlers || {}
  let conn = null
  let ready = false
  let apkStatus = -1
  let seq = 0
  let frames = 0
  let samples = 0
  let dropped = 0
  let sent = 0
  let failed = 0
  let timeouts = 0
  let lastError = ''
  let queue = []
  let inFlight = 0
  let pollTimer = null
  let intervalMs = 60
  let disposed = false
  let payloadMode = 'object'
  let consecutiveFailures = 0
  let modeSwitches = 0
  let deviceInfo = {}

  function emit(name, payload) {
    const fn = cb[name]
    if ('function' == typeof fn) fn(payload)
  }

  function updateReady(next, reason) {
    if (ready === next) return
    ready = next
    emit('status', {
      ready: ready,
      reason: reason || ''
    })
  }

  function pack(msg) {
    return 'string' === payloadMode ? JSON.stringify(msg) : msg
  }

  function pump() {
    if (disposed || !conn || !ready) return
    while (inFlight < MAX_INFLIGHT && queue.length > 0) sendOne(queue.shift())
  }

  function sendOne(msg) {
    inFlight++
    let settled = false
    const wd = setTimeout(function () {
      finish(false, -1, true)
    }, SEND_TIMEOUT_MS)

    function finish(ok, code, isTimeout) {
      if (settled) return
      settled = true
      clearTimeout(wd)
      inFlight--
      if (ok) {
        sent++
        consecutiveFailures = 0
      } else {
        failed++
        if (isTimeout) timeouts++
        lastError = isTimeout ? 'timeout' : 'send:' + code
        consecutiveFailures++
        if (consecutiveFailures >= 2 && modeSwitches < 4) {
          payloadMode = 'object' === payloadMode ? 'string' : 'object'
          modeSwitches++
          consecutiveFailures = 0
          emit('mode', payloadMode)
        }
        emit('error', {
          where: isTimeout ? 'timeout' : 'send',
          code: code
        })
        if (queue.length < 2) queue.unshift(msg)
        else dropped++
      }
      pump()
    }

    try {
      conn.send({
        data: pack(msg),
        success: function () {
          finish(true, 0, false)
        },
        fail: function (res, code) {
          finish(false, code, false)
        }
      })
    } catch (e) {
      finish(false, 'throw', false)
    }
  }

  function enqueue(msg) {
    queue.push(msg)
    while (queue.length > MAX_QUEUE) {
      queue.shift()
      dropped++
    }
    pump()
  }

  function refresh() {
    if (!conn || disposed) return
    if (conn.getApkStatus) {
      try {
        apkStatus = conn.getApkStatus()
        emit('apk', apkStatus)
      } catch (e) {}
    }
    conn.getReadyState({
      success: function (res) {
        updateReady(res && 1 === res.status, 'readyState')
        if (ready) pump()
      },
      fail: function (data, code) {
        updateReady(false, 'readyState:' + code)
      }
    })
  }

  function startPolling() {
    if (pollTimer) return
    pollTimer = setInterval(function () {
      refresh()
    }, POLL_MS)
  }

  function stopPolling() {
    if (pollTimer) {
      clearInterval(pollTimer)
      pollTimer = null
    }
  }

  function bind() {
    conn = interconnect.instance()
    conn.onopen = function (res) {
      if (disposed) return
      updateReady(true, res && res.isReconnected ? 'reconnected' : 'open')
      try {
        if (conn.getApkStatus) {
          apkStatus = conn.getApkStatus()
          emit('apk', apkStatus)
        }
      } catch (e) {}
      queue.unshift(buildHello(intervalMs, deviceInfo))
      queue.unshift(buildEvent('ready', { interval: intervalMs }))
      pump()
    }
    conn.onclose = function (res) {
      if (disposed) return
      updateReady(false, 'onclose')
      emit('closed', res)
    }
    conn.onerror = function (res) {
      if (disposed) return
      emit('error', {
        where: 'onerror',
        code: res && res.code,
        data: res && res.data
      })
      refresh()
    }
    conn.onmessage = function (res) {
      if (disposed) return
      updateReady(true, 'uplink')
      const cmd = parseCommand(res && res.data)
      cmd ? emit('command', cmd) : emit('message', res && res.data)
    }
    refresh()
  }

  return {
    start: function () {
      if (conn) refresh()
      else {
        try {
          bind()
        } catch (e) {
          emit('error', {
            where: 'instance',
            code: -1,
            data: String(e)
          })
        }
      }
      startPolling()
    },
    setIntervalMs: function (ms) {
      intervalMs = ms
    },
    getIntervalMs: function () {
      return intervalMs
    },
    setDeviceInfo: function (info) {
      deviceInfo = info || {}
      if (conn && ready) {
        enqueue(buildHello(intervalMs, deviceInfo))
      }
    },
    getDeviceInfo: function () {
      return deviceInfo
    },
    isReady: function () {
      return ready
    },
    pushBatch: function (batch, dt) {
      if (!batch || 0 === batch.length) return 0
      seq++
      frames++
      samples += batch.length
      enqueue(buildFrame(seq, batch, dt > 0 ? dt : intervalMs))
      return seq
    },
    sendEvent: function (name, extra) {
      enqueue(buildEvent(name, extra))
    },
    sendObject: function (obj) {
      enqueue(obj)
    },
    diagnose: function (timeout) {
      if (!conn) return
      conn.diagnosis({
        timeout: timeout || 3000,
        success: function (res) {
          emit('diag', res)
        },
        fail: function (data, code) {
          emit('diag', { status: code })
        }
      })
    },
    stats: function () {
      return {
        ready: ready,
        apkStatus: apkStatus,
        seq: seq,
        frames: frames,
        samples: samples,
        queued: queue.length,
        inflight: inFlight,
        dropped: dropped,
        sent: sent,
        failed: failed,
        timeouts: timeouts,
        lastError: lastError,
        mode: payloadMode
      }
    },
    resetStats: function () {
      frames = 0
      samples = 0
      dropped = 0
      sent = 0
      failed = 0
      timeouts = 0
      lastError = ''
    },
    dispose: function () {
      disposed = true
      stopPolling()
      queue = []
      conn = null
      ready = false
      inFlight = 0
    }
  }
}
