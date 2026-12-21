// SPDX-License-Identifier: AGPL-3.0-or-later
// LX Music 2.0 host, aligned with Coda 0.1.7 LXHostPreload for QuickJS.
// Web platform helpers below are generic sandbox compatibility, not source-specific.
'use strict'
globalThis.__coda_setup__ = (key, scriptInfo) => {
  delete globalThis.__coda_setup__
  const host = globalThis.__coda_host__
  delete globalThis.__coda_host__

  const send = (action, data) => host.call(key, action, JSON.stringify(data === undefined ? null : data))
  const MAX_TEXT = 4 * 1024 * 1024
  const checked = (text) => {
    if (typeof text === 'string' && text.length > MAX_TEXT) throw new Error('Input too long')
    return text
  }

  // UTF-8 and Base64 backed by native QuickJS typed-array helpers where available.
  const HEX_LUT = Array.from({ length: 256 }, (_, i) => (i < 16 ? '0' : '') + i.toString(16))
  const utf8Encode = (text) => {
    const str = String(text)
    const len = str.length
    let byteLen = 0
    for (let i = 0; i < len; i++) {
      let c = str.charCodeAt(i)
      if (c < 0x80) byteLen += 1
      else if (c < 0x800) byteLen += 2
      else if (c >= 0xd800 && c < 0xdc00 && i + 1 < len) {
        const next = str.charCodeAt(i + 1)
        if (next >= 0xdc00 && next < 0xe000) { byteLen += 4; i++ }
        else byteLen += 3
      } else byteLen += 3
    }
    const out = new Uint8Array(byteLen)
    let pos = 0
    for (let i = 0; i < len; i++) {
      let code = str.charCodeAt(i)
      if (code >= 0xd800 && code < 0xdc00 && i + 1 < len) {
        const next = str.charCodeAt(i + 1)
        if (next >= 0xdc00 && next < 0xe000) {
          code = 0x10000 + ((code - 0xd800) << 10) + (next - 0xdc00)
          i++
        }
      }
      if (code < 0x80) out[pos++] = code
      else if (code < 0x800) { out[pos++] = 0xc0 | (code >> 6); out[pos++] = 0x80 | (code & 63) }
      else if (code < 0x10000) { out[pos++] = 0xe0 | (code >> 12); out[pos++] = 0x80 | ((code >> 6) & 63); out[pos++] = 0x80 | (code & 63) }
      else { out[pos++] = 0xf0 | (code >> 18); out[pos++] = 0x80 | ((code >> 12) & 63); out[pos++] = 0x80 | ((code >> 6) & 63); out[pos++] = 0x80 | (code & 63) }
    }
    return out
  }
  const utf8Decode = (bytes) => {
    const len = bytes.length
    if (len === 0) return ''
    let out = ''
    let asciiStart = 0
    for (let i = 0; i < len;) {
      const b = bytes[i]
      if (b < 0x80) {
        if (i - asciiStart >= 8192) {
          out += String.fromCharCode.apply(null, bytes.subarray ? bytes.subarray(asciiStart, i) : bytes.slice(asciiStart, i))
          asciiStart = i
        }
        i++
        continue
      }
      if (i > asciiStart) {
        out += String.fromCharCode.apply(null, bytes.subarray ? bytes.subarray(asciiStart, i) : bytes.slice(asciiStart, i))
      }
      let code
      if (b >= 0xf0) { code = ((b & 7) << 18) | ((bytes[i + 1] & 63) << 12) | ((bytes[i + 2] & 63) << 6) | (bytes[i + 3] & 63); i += 4 }
      else if (b >= 0xe0) { code = ((b & 15) << 12) | ((bytes[i + 1] & 63) << 6) | (bytes[i + 2] & 63); i += 3 }
      else if (b >= 0xc0) { code = ((b & 31) << 6) | (bytes[i + 1] & 63); i += 2 }
      else { code = 0xfffd; i += 1 }
      out += String.fromCodePoint(code)
      asciiStart = i
    }
    if (asciiStart < len) {
      out += String.fromCharCode.apply(null, bytes.subarray ? bytes.subarray(asciiStart, len) : bytes.slice(asciiStart, len))
    }
    return out
  }
  const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
  const b64Encode = (bytes) => (bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)).toBase64()
  const b64Decode = (text) => {
    const clean = String(text).replace(/[^A-Za-z0-9+/_-]/g, '').replace(/-/g, '+').replace(/_/g, '/')
    const mod = clean.length & 3
    if (mod !== 1) {
      const padded = mod === 0 ? clean : mod === 2 ? clean + '==' : clean + '='
      try { return Uint8Array.fromBase64(padded) } catch (_) {}
    }
    const bytes = []
    let buffer = 0
    let bits = 0
    for (let i = 0; i < clean.length; i++) {
      const idx = B64.indexOf(clean.charAt(i))
      if (idx < 0) continue
      buffer = (buffer << 6) | idx
      bits += 6
      if (bits >= 8) {
        bits -= 8
        bytes.push((buffer >> bits) & 0xff)
      }
    }
    return new Uint8Array(bytes)
  }
  const toBytes = (data) => {
    if (typeof data === 'string') return utf8Encode(data)
    if (data instanceof Uint8Array) return data
    if (ArrayBuffer.isView(data)) return new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
    if (data instanceof ArrayBuffer) return new Uint8Array(data)
    if (Array.isArray(data)) return new Uint8Array(data)
    throw new Error('Unsupported data type: ' + typeof data)
  }

  // Timers run on the native queue.
  const timers = new Map()
  let timerSeq = 1
  const setTimeout_ = function(callback, delay) {
    const args = Array.prototype.slice.call(arguments, 2)
    if (typeof callback !== 'function') throw new Error('callback required a function')
    const id = timerSeq++
    timers.set(id, { callback, args, repeat: 0 })
    host.setTimeout(key, id, Math.max(0, Number(delay) || 0))
    return id
  }
  const setInterval_ = function(callback, delay) {
    const args = Array.prototype.slice.call(arguments, 2)
    if (typeof callback !== 'function') throw new Error('callback required a function')
    const id = timerSeq++
    const interval = Math.max(10, Number(delay) || 0)
    timers.set(id, { callback, args, repeat: interval })
    host.setTimeout(key, id, interval)
    return id
  }
  const clearTimer = (id) => { timers.delete(id) }
  // The caller needs a business failure reason (for example, expiring access).
  // Never marshal arbitrary objects, source snippets or a diagnostic stack with the reply.
  const failureReason = (err) => {
    if (typeof err === 'string') return err.slice(0, 512)
    if (err && typeof err.message === 'string') return err.message.slice(0, 512)
    return 'Source request failed'
  }
  const fireTimer = (id) => {
    const timer = timers.get(id)
    if (!timer) return
    if (timer.repeat) host.setTimeout(key, id, timer.repeat)
    else timers.delete(id)
    timer.callback.apply(timer, timer.args)
  }

  // HTTP, performed by the host.
  const pendingRequests = new Map()
  let requestSeq = 1
  let callGeneration = 0
  const request = (url, options, callback) => {
    if (typeof options === 'function') { callback = options; options = {} }
    options = options || {}
    const method = options.method === undefined ? 'get' : options.method
    const timeout = options.timeout, headers = options.headers, body = options.body
    const form = options.form, formData = options.formData, binary = options.binary
    const id = String(requestSeq++)
    pendingRequests.set(id, callback)
    send('request', {
      id,
      url: String(url),
      method: String(method).toUpperCase(),
      timeout: typeof timeout === 'number' && timeout > 0 ? timeout : 0,
      headers: headers || {},
      body: body === undefined ? null : body,
      form: form || null,
      formData: formData || null,
      binary: binary === true,
    })
    return () => {
      if (pendingRequests.delete(id)) send('cancel', { id })
    }
  }
  const handleResponse = (data) => {
    const id = data.id, error = data.error, response = data.response
    const callback = pendingRequests.get(id)
    if (!pendingRequests.delete(id) || typeof callback !== 'function') return
    if (error) return callback(new Error(error), null, null)
    if (response.bodyBase64 != null) {
      response.body = b64Decode(response.bodyBase64)
      delete response.bodyBase64
    } else if (typeof response.body === 'string') {
      // Plain text is a valid response. Never serialize parser errors or body excerpts.
      try { response.body = JSON.parse(response.body) } catch (ignored) {}
    }
    callback(null, response, response.body)
  }

  // Events.
  const EVENT_NAMES = { request: 'request', inited: 'inited', updateAlert: 'updateAlert' }
  // Platforms some scripts register under their own key, by that key. Each
  // serves only where the script does not declare the platform itself; it
  // is asked under its own key.
  const PLATFORM_ALIASES = { qsvip: 'qs' }
  // The script's key for each platform served through an alias.
  const sourceKeys = Object.create(null)
  let requestHandler = null
  let isInited = false
  let isAlerted = false

  const describe = (source) => {
    if (!source || source.type !== 'music') return null
    return {
      name: typeof source.name === 'string' ? source.name : '',
      actions: Array.isArray(source.actions) ? source.actions.filter(a => typeof a === 'string') : [],
      qualitys: Array.isArray(source.qualitys) ? source.qualitys.filter(q => typeof q === 'string') : [],
    }
  }
  const servesMusic = (source) => !!source && source.actions.includes('musicUrl')

  const handleInited = (info) => {
    const sources = Object.create(null)
    const declared = (info && info.sources) || {}
    // The host validates source IDs against the same rules as catalog
    // plugins. Keep each registered key so a new catalog can match by ID.
    for (const platform of Object.keys(declared)) {
      if (Object.hasOwn(PLATFORM_ALIASES, platform)) continue
      const source = describe(declared[platform])
      if (servesMusic(source)) sources[platform] = source
    }
    for (const key of Object.keys(PLATFORM_ALIASES)) {
      const platform = PLATFORM_ALIASES[key]
      const source = describe(declared[key])
      if (!servesMusic(source) || servesMusic(sources[platform])) continue
      sources[platform] = source
      sourceKeys[platform] = key
    }
    send('inited', { sources })
  }

  const handleCall = (data) => {
    // Calls are serialized. No prior HTTP subscription survives a completed turn.
    callGeneration++
    pendingRequests.clear()
    const id = data.id, source = sourceKeys[data.source] || data.source, action = data.action, info = data.info
    const fail = (err) => send('reply', { id, ok: false, error: failureReason(err),
      unavailable: !!err && (err.code === 'no-stream' || err.code === 'unavailable') })
    if (!requestHandler) return fail('The script did not register a request handler')
    const generation = callGeneration
    try {
      Promise.resolve(requestHandler.call(globalThis.lx, { source, action, info })).then(result => {
        if (generation !== callGeneration) return
        if (action !== 'musicUrl') throw new Error('Unsupported action')
        if (result == null || result === '') return send('reply', { id, ok: false, unavailable: true })
        // Only select the address and its own playback authorization. Never
        // serialize script headers, credentials, diagnostics or the whole object.
        const address = o => o && typeof o === 'object' && (o.url || o.playUrl || o.music_url)
        const holder = typeof result === 'string' ? null : address(result) ? result : result && result.data
        const url = typeof result === 'string' ? result : address(holder)
        if (typeof url !== 'string' || url.length > 4096 || !/^https?:/i.test(url)) throw new Error('Invalid music URL')
        const reply = { id, ok: true, url }
        if (data.platform === 'qs' && holder) {
          const auth = holder.spade_a ?? holder.spadeA ?? holder.play_auth
          if (auth != null) {
            if (typeof auth !== 'string' || !auth.trim() || auth.length > 8192) throw new Error('Invalid playback authorization')
            reply.playAuth = auth
          }
        }
        send('reply', reply)
      }).catch(err => { if (generation === callGeneration) fail(err) })
    } catch (err) {
      fail(err)
    }
  }

  const utils = {
    crypto: {
      md5(text) {
        if (typeof text !== 'string') throw new Error('param required a string')
        return host.md5(checked(text))
      },
      randomBytes(size) {
        const bytes = new Uint8Array(size)
        for (let i = 0; i < size; i++) bytes[i] = Math.floor(Math.random() * 256)
        return bytes
      },
      aesEncrypt(buffer, mode, keyBytes, iv) {
        const result = host.aesEncrypt(b64Encode(toBytes(buffer)), b64Encode(toBytes(keyBytes)),
                                       iv == null ? '' : b64Encode(toBytes(iv)), String(mode))
        if (result == null) throw new Error('aesEncrypt failed')
        return b64Decode(result)
      },
      rsaEncrypt(buffer, publicKey) {
        if (typeof publicKey !== 'string') throw new Error('Invalid RSA key')
        const result = host.rsaEncrypt(b64Encode(toBytes(buffer)), publicKey)
        if (result == null) throw new Error('rsaEncrypt failed')
        return b64Decode(result)
      },
    },
    buffer: {
      from(input, encoding) {
        if (typeof input === 'string') {
          switch (encoding) {
            case 'base64': return b64Decode(input)
            case 'hex': {
              const len = input.length >>> 1
              const out = new Uint8Array(len)
              let written = 0
              for (let i = 0; i < len; i++) {
                const byte = parseInt(input.slice(i * 2, i * 2 + 2), 16)
                if (!Number.isNaN(byte)) out[written++] = byte
              }
              return written === len ? out : out.subarray(0, written)
            }
            case 'binary':
            case 'latin1': {
              const out = new Uint8Array(input.length)
              for (let i = 0; i < input.length; i++) out[i] = input.charCodeAt(i) & 0xff
              return out
            }
            default: return utf8Encode(input)
          }
        }
        if (Array.isArray(input) || ArrayBuffer.isView(input)) return new Uint8Array(input)
        if (input instanceof ArrayBuffer) return new Uint8Array(input)
        throw new Error('Unsupported input type')
      },
      bufToString(buf, format) {
        const bytes = toBytes(buf)
        switch (format) {
          case 'hex': {
            let out = ''
            for (let i = 0; i < bytes.length; i += 4096) {
              const end = i + 4096 < bytes.length ? i + 4096 : bytes.length
              const chunk = new Array(end - i)
              for (let j = i; j < end; j++) chunk[j - i] = HEX_LUT[bytes[j]]
              out += chunk.join('')
            }
            return out
          }
          case 'base64': return b64Encode(bytes)
          case 'binary':
          case 'latin1': {
            let out = ''
            for (let i = 0; i < bytes.length; i += 8192) {
              const end = i + 8192 < bytes.length ? i + 8192 : bytes.length
              out += String.fromCharCode.apply(null, bytes.subarray(i, end))
            }
            return out
          }
          default: return utf8Decode(bytes)
        }
      },
    },
  }

  // Standard web helpers. btoa/atob follow the platform binary-string contract.
  if (typeof globalThis.btoa !== 'function') {
    globalThis.btoa = (text) => {
      const s = String(text)
      const out = new Uint8Array(s.length)
      for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i) & 255
      return b64Encode(out)
    }
  }
  if (typeof globalThis.atob !== 'function') {
    globalThis.atob = (text) => {
      const bytes = b64Decode(text)
      let out = ''
      for (let i = 0; i < bytes.length; i += 8192) {
        const end = i + 8192 < bytes.length ? i + 8192 : bytes.length
        out += String.fromCharCode.apply(null, bytes.subarray(i, end))
      }
      return out
    }
  }
  if (typeof globalThis.TextEncoder !== 'function') {
    function TextEncoder() {}
    TextEncoder.prototype.encode = (text) => new Uint8Array(utf8Encode(String(text == null ? '' : text)))
    globalThis.TextEncoder = TextEncoder
  }
  if (typeof globalThis.TextDecoder !== 'function') {
    function TextDecoder() {}
    TextDecoder.prototype.decode = (bytes) => utf8Decode(Array.from(bytes || []))
    globalThis.TextDecoder = TextDecoder
  }
  // Ignore arbitrary script output before attempting to stringify it.
  const noop = () => {}
  globalThis.console = { log: noop, info: noop, warn: noop, error: noop, debug: noop, trace: noop, stdout: noop }
  if (typeof globalThis.window === 'undefined') globalThis.window = globalThis
  if (typeof globalThis.self === 'undefined') globalThis.self = globalThis

  let revealed = false
  const mark = () => {
    if (revealed) return
    revealed = true
    host.touch(key)
  }
  const markCall = (fn) => function() {
    mark()
    return fn.apply(this, arguments)
  }
  const api = {
    EVENT_NAMES,
    request,
    send(eventName, data) {
      return new Promise((resolve, reject) => {
        switch (eventName) {
          case EVENT_NAMES.inited:
            if (isInited) return reject(new Error('Script is inited'))
            isInited = true
            handleInited(data)
            return resolve()
          case EVENT_NAMES.updateAlert:
            if (isAlerted) return reject(new Error('The update alert can only be called once.'))
            isAlerted = true
            if (!data || typeof data.log !== 'string') return reject(new Error('log is required.'))
            send('updateAlert', {
              log: data.log.slice(0, 1024),
              updateUrl: typeof data.updateUrl === 'string' && /^https:\/\//i.test(data.updateUrl) ? data.updateUrl.slice(0, 1024) : null,
            })
            return resolve()
          default:
            return reject(new Error('The event is not supported: ' + eventName))
        }
      })
    },
    on(eventName, handler) {
      if (eventName !== EVENT_NAMES.request) return Promise.reject(new Error('The event is not supported: ' + eventName))
      requestHandler = handler
      return Promise.resolve()
    },
    utils,
    currentScriptInfo: scriptInfo,
    version: '2.0.0',
    env: 'mobile',
  }
  const deepFreeze = (value) => {
    if (value == null || (typeof value !== 'object' && typeof value !== 'function') || Object.isFrozen(value)) return
    Object.freeze(value)
    const children = Object.values(value)
    for (let i = 0; i < children.length; i++) deepFreeze(children[i])
  }
  deepFreeze(api)
  const lx = Object.freeze({
    get EVENT_NAMES() { mark(); return api.EVENT_NAMES },
    request: markCall(api.request),
    send: markCall(api.send),
    on: markCall(api.on),
    utils: api.utils,
    currentScriptInfo: api.currentScriptInfo,
    version: api.version,
    env: api.env,
  })
  Object.defineProperty(globalThis, 'lx', { value: lx, writable: false, configurable: false, enumerable: true })
  globalThis.setTimeout = setTimeout_
  globalThis.clearTimeout = clearTimer
  globalThis.setInterval = setInterval_
  globalThis.clearInterval = clearTimer

  const native = (callerKey, action, payload) => {
    if (callerKey !== key) return
    const data = payload == null ? null : JSON.parse(payload)
    switch (action) {
      case 'timer': return fireTimer(data)
      case 'response': return handleResponse(data)
      case 'call': return handleCall(data)
      case 'cancel':
        callGeneration++
        pendingRequests.clear()
        timers.clear()
        return
    }
  }
  Object.defineProperty(globalThis, '__coda_native__', {
    enumerable: false,
    configurable: false,
    writable: false,
    value: native,
  })
  return native
}
