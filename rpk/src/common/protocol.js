export const PROTOCOL_VERSION = 1
export const DEVICE_LABEL = 'sensor-forward'
export const SCALE = 1000

export const INTERVALS = [
  { key: 'game', ms: 20, label: '20ms' },
  { key: 'ui', ms: 60, label: '60ms' },
  { key: 'normal', ms: 200, label: '200ms' }
]

export function intervalByKey(key) {
  for (let i = 0; i < INTERVALS.length; i++) {
    if (INTERVALS[i].key === key) return INTERVALS[i]
  }
  return INTERVALS[2]
}

export function round3(v) {
  return Math.round(1000 * v) / 1000
}

export function buildHello(intervalMs, info) {
  return {
    t: 'hello',
    v: PROTOCOL_VERSION,
    src: DEVICE_LABEL,
    ts: Date.now(),
    interval: intervalMs,
    dev: info || {}
  }
}

/**
 * Build an accelerometer frame.
 * samples: array of [x, y, z, sampleEpochMs] (sampleEpochMs optional)
 * ts  = epoch ms of the first sample in the frame
 * dt  = nominal sampling interval (ms)
 * tt  = per-sample offset in ms relative to ts (real callback times)
 */
export function buildFrame(seq, samples, dt) {
  const d = []
  const tt = []
  let t0 = samples.length && 'number' == typeof samples[0][3] ? samples[0][3] : Date.now()
  let last = t0
  for (let i = 0; i < samples.length; i++) {
    const s = samples[i]
    let t = 'number' == typeof s[3] ? s[3] : last
    if (t < last) t = last
    if (i === 0) t0 = t
    last = t
    d.push([
      Math.round(s[0] * SCALE),
      Math.round(s[1] * SCALE),
      Math.round(s[2] * SCALE)
    ])
    tt.push(Math.max(0, Math.round(t - t0)))
  }
  return {
    t: 'a',
    s: seq,
    ts: Math.round(t0),
    dt: dt > 0 ? dt : 0,
    u: SCALE,
    d: d,
    tt: tt
  }
}

export function buildEvent(name, extra) {
  const msg = {
    t: 'evt',
    v: PROTOCOL_VERSION,
    ts: Date.now(),
    e: name
  }
  if (extra) {
    for (const k in extra) msg[k] = extra[k]
  }
  return msg
}

export function parseCommand(raw) {
  let msg = raw
  if ('string' == typeof raw) {
    try {
      msg = JSON.parse(raw)
    } catch (e) {
      return null
    }
  }
  if (!msg || 'cmd' !== msg.t || 'string' != typeof msg.c) return null
  return msg
}

export function formatFixed(value, digits) {
  const n = 'number' == typeof value ? value : 0
  const s = n.toFixed(null == digits ? 2 : digits)
  return n >= 0 ? '+' + s : s
}
