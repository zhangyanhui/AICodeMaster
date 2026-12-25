(function () {
  var G = typeof globalThis !== 'undefined' ? globalThis : (typeof self !== 'undefined' ? self : null);
  if (!G) return;

  if (!Object.hasOwn) {
    Object.defineProperty(Object, 'hasOwn', {
      value: function (object, property) {
        if (object == null) {
          throw new TypeError('Cannot convert undefined or null to object');
        }
        return Object.prototype.hasOwnProperty.call(Object(object), property);
      },
      writable: true,
      configurable: true
    });
  }

  function at(n) {
    n = Math.trunc(n) || 0;
    if (n < 0) n += this.length;
    if (n < 0 || n >= this.length) return undefined;
    return this[n];
  }
  if (!Array.prototype.at) {
    Object.defineProperty(Array.prototype, 'at', { value: at, writable: true, configurable: true });
  }
  if (!String.prototype.at) {
    Object.defineProperty(String.prototype, 'at', { value: at, writable: true, configurable: true });
  }
  var typedNames = ['Int8Array', 'Uint8Array', 'Uint8ClampedArray', 'Int16Array', 'Uint16Array',
    'Int32Array', 'Uint32Array', 'BigInt64Array', 'BigUint64Array', 'Float32Array', 'Float64Array'];
  for (var ti = 0; ti < typedNames.length; ti++) {
    var Typed = G[typedNames[ti]];
    if (Typed && Typed.prototype && !Typed.prototype.at) {
      Object.defineProperty(Typed.prototype, 'at', { value: at, writable: true, configurable: true });
    }
  }

  function toLength(value) {
    var len = Number(value);
    if (!isFinite(len) || len <= 0) return 0;
    return Math.min(Math.floor(len), 9007199254740991);
  }
  function requireCallable(fn, name) {
    if (typeof fn !== 'function') {
      throw new TypeError(name + ' must be a function');
    }
    return fn;
  }

  if (!Array.prototype.findLast) {
    Object.defineProperty(Array.prototype, 'findLast', {
      value: function (predicate, thisArg) {
        if (this == null) throw new TypeError('Cannot convert undefined or null to object');
        var fn = requireCallable(predicate, 'predicate');
        var list = Object(this);
        for (var i = toLength(list.length) - 1; i >= 0; i--) {
          if (fn.call(thisArg, list[i], i, list)) return list[i];
        }
        return undefined;
      },
      writable: true,
      configurable: true
    });
  }
  if (!Array.prototype.findLastIndex) {
    Object.defineProperty(Array.prototype, 'findLastIndex', {
      value: function (predicate, thisArg) {
        if (this == null) throw new TypeError('Cannot convert undefined or null to object');
        var fn = requireCallable(predicate, 'predicate');
        var list = Object(this);
        for (var i = toLength(list.length) - 1; i >= 0; i--) {
          if (fn.call(thisArg, list[i], i, list)) return i;
        }
        return -1;
      },
      writable: true,
      configurable: true
    });
  }
  if (!Array.prototype.toSorted) {
    Object.defineProperty(Array.prototype, 'toSorted', {
      value: function (compareFn) {
        if (this == null) throw new TypeError('Cannot convert undefined or null to object');
        if (compareFn !== undefined && typeof compareFn !== 'function') {
          throw new TypeError('The comparison function must be either a function or undefined');
        }
        var copy = Array.prototype.slice.call(Object(this));
        return copy.sort(compareFn);
      },
      writable: true,
      configurable: true
    });
  }
  if (!Array.prototype.toReversed) {
    Object.defineProperty(Array.prototype, 'toReversed', {
      value: function () {
        if (this == null) throw new TypeError('Cannot convert undefined or null to object');
        return Array.prototype.slice.call(Object(this)).reverse();
      },
      writable: true,
      configurable: true
    });
  }
  if (!Array.prototype.toSpliced) {
    Object.defineProperty(Array.prototype, 'toSpliced', {
      value: function () {
        if (this == null) throw new TypeError('Cannot convert undefined or null to object');
        var copy = Array.prototype.slice.call(Object(this));
        Array.prototype.splice.apply(copy, arguments);
        return copy;
      },
      writable: true,
      configurable: true
    });
  }
  if (!Array.prototype.with) {
    Object.defineProperty(Array.prototype, 'with', {
      value: function (index, value) {
        if (this == null) throw new TypeError('Cannot convert undefined or null to object');
        var list = Object(this);
        var len = toLength(list.length);
        var relative = Math.trunc(index) || 0;
        var actual = relative < 0 ? len + relative : relative;
        if (actual < 0 || actual >= len) throw new RangeError('Invalid index');
        var copy = Array.prototype.slice.call(list);
        copy[actual] = value;
        return copy;
      },
      writable: true,
      configurable: true
    });
  }

  if (typeof Promise !== 'undefined' && !Promise.withResolvers) {
    Object.defineProperty(Promise, 'withResolvers', {
      value: function () {
        var resolve;
        var reject;
        var promise = new this(function (res, rej) {
          resolve = res;
          reject = rej;
        });
        return { promise: promise, resolve: resolve, reject: reject };
      },
      writable: true,
      configurable: true
    });
  }
  if (typeof Promise !== 'undefined' && !Promise.try) {
    Object.defineProperty(Promise, 'try', {
      value: function (fn) {
        var args = Array.prototype.slice.call(arguments, 1);
        return new this(function (resolve) {
          resolve(fn.apply(undefined, args));
        });
      },
      writable: true,
      configurable: true
    });
  }

  var abortReasons = typeof WeakMap !== 'undefined' ? new WeakMap() : null;
  function makeAbortError() {
    try {
      return new DOMException('signal is aborted without reason', 'AbortError');
    } catch (e) {
      var err = new Error('signal is aborted without reason');
      err.name = 'AbortError';
      return err;
    }
  }
  if (typeof AbortController !== 'undefined' && typeof AbortSignal !== 'undefined') {
    var signalProto = AbortSignal.prototype;
    if (!('reason' in signalProto)) {
      try {
        Object.defineProperty(signalProto, 'reason', {
          configurable: true,
          get: function () {
            if (!this.aborted) return undefined;
            var reason = abortReasons ? abortReasons.get(this) : undefined;
            return reason !== undefined ? reason : makeAbortError();
          }
        });
      } catch (e) {}
    }
    if (!signalProto.throwIfAborted) {
      try {
        Object.defineProperty(signalProto, 'throwIfAborted', {
          configurable: true,
          writable: true,
          value: function () {
            if (this.aborted) {
              throw this.reason !== undefined ? this.reason : makeAbortError();
            }
          }
        });
      } catch (e) {}
    }
    var nativeAbort = AbortController.prototype.abort;
    if (typeof nativeAbort === 'function' && abortReasons) {
      var patchedAbort = function (reason) {
        var signal = this && this.signal;
        if (signal && !signal.aborted) {
          try {
            abortReasons.set(signal, reason === undefined ? makeAbortError() : reason);
          } catch (e) {}
        }
        return nativeAbort.apply(this, arguments);
      };
      try {
        Object.defineProperty(AbortController.prototype, 'abort', {
          configurable: true,
          writable: true,
          value: patchedAbort
        });
      } catch (e) {
        try { AbortController.prototype.abort = patchedAbort; } catch (e2) {}
      }
    }
    if (!AbortSignal.any) {
      try {
        Object.defineProperty(AbortSignal, 'any', {
          configurable: true,
          writable: true,
          value: function (signals) {
            if (signals == null || typeof signals[Symbol.iterator] !== 'function') {
              throw new TypeError("Failed to execute 'any' on 'AbortSignal': The provided value cannot be converted to a sequence.");
            }
            var list = Array.from(signals);
            var controller = new AbortController();
            var out = controller.signal;
            var cleanups = [];
            var aborted = false;
            function abortFrom(source) {
              if (aborted) return;
              aborted = true;
              var reason;
              try { reason = source.reason; } catch (e) {}
              if (reason === undefined) reason = makeAbortError();
              var pending = cleanups;
              cleanups = [];
              for (var i = 0; i < pending.length; i++) {
                try { pending[i](); } catch (e) {}
              }
              controller.abort(reason);
            }
            for (var i = 0; i < list.length && !out.aborted; i++) {
              var source = list[i];
              if (!source || typeof source.addEventListener !== 'function') {
                throw new TypeError("Failed to execute 'any' on 'AbortSignal': Failed to convert value to 'AbortSignal'.");
              }
              if (source.aborted) {
                abortFrom(source);
                break;
              }
              (function (src) {
                var onAbort = function () { abortFrom(src); };
                src.addEventListener('abort', onAbort, { once: true });
                cleanups.push(function () {
                  try { src.removeEventListener('abort', onAbort); } catch (e) {}
                });
              })(source);
            }
            return out;
          }
        });
      } catch (e) {}
    }
    if (!AbortSignal.abort) {
      try {
        Object.defineProperty(AbortSignal, 'abort', {
          configurable: true,
          writable: true,
          value: function (reason) {
            var controller = new AbortController();
            controller.abort(reason);
            return controller.signal;
          }
        });
      } catch (e) {}
    }
  }

  if (typeof structuredClone !== 'function') {
    var cloneValue = function (value, seen) {
      if (value === null || typeof value !== 'object') {
        if (typeof value === 'function') {
          throw new TypeError('function could not be cloned');
        }
        return value;
      }
      if (seen.has(value)) return seen.get(value);
      var tag = Object.prototype.toString.call(value);
      switch (tag) {
        case '[object Date]':
          return new Date(value.getTime());
        case '[object RegExp]':
          var clonedRegExp = new RegExp(value.source, value.flags);
          clonedRegExp.lastIndex = value.lastIndex;
          return clonedRegExp;
        case '[object ArrayBuffer]': {
          var clonedBuffer = value.slice(0);
          seen.set(value, clonedBuffer);
          return clonedBuffer;
        }
        case '[object SharedArrayBuffer]': {
          if (typeof SharedArrayBuffer === 'undefined') return value;
          var shared = new SharedArrayBuffer(value.byteLength);
          new Uint8Array(shared).set(new Uint8Array(value));
          seen.set(value, shared);
          return shared;
        }
        case '[object DataView]': {
          var clonedDataBuffer = cloneValue(value.buffer, seen);
          return new DataView(clonedDataBuffer, value.byteOffset, value.byteLength);
        }
        case '[object Map]': {
          var map = new Map();
          seen.set(value, map);
          value.forEach(function (mapValue, mapKey) {
            map.set(cloneValue(mapKey, seen), cloneValue(mapValue, seen));
          });
          return map;
        }
        case '[object Set]': {
          var set = new Set();
          seen.set(value, set);
          value.forEach(function (setValue) {
            set.add(cloneValue(setValue, seen));
          });
          return set;
        }
        case '[object Error]': {
          var clonedError = new Error(value.message);
          clonedError.name = value.name;
          try { clonedError.stack = value.stack; } catch (e) {}
          seen.set(value, clonedError);
          return clonedError;
        }
        case '[object Array]': {
          var array = new Array(value.length);
          seen.set(value, array);
          for (var i = 0; i < value.length; i++) {
            if (i in value) array[i] = cloneValue(value[i], seen);
          }
          return array;
        }
        case '[object Number]':
          return new Number(value.valueOf());
        case '[object String]':
          return new String(value.valueOf());
        case '[object Boolean]':
          return new Boolean(value.valueOf());
        case '[object Blob]':
        case '[object File]':
        case '[object ImageBitmap]':
          return value;
        default:
          if (typeof ArrayBuffer !== 'undefined' && ArrayBuffer.isView(value)) {
            var clonedViewBuffer = cloneValue(value.buffer, seen);
            return new value.constructor(clonedViewBuffer, value.byteOffset, value.length);
          }
          var object = Object.create(Object.getPrototypeOf(value) === null ? null : Object.prototype);
          seen.set(value, object);
          var keys = Object.keys(value);
          for (var k = 0; k < keys.length; k++) {
            object[keys[k]] = cloneValue(value[keys[k]], seen);
          }
          return object;
      }
    };
    try {
      Object.defineProperty(G, 'structuredClone', {
        configurable: true,
        writable: true,
        value: function (value) {
          return cloneValue(value, new Map());
        }
      });
    } catch (e) {}
  }

  if (typeof URL !== 'undefined') {
    if (!URL.canParse) {
      try {
        Object.defineProperty(URL, 'canParse', {
          configurable: true,
          writable: true,
          value: function (url, base) {
            try {
              new URL(url, base);
              return true;
            } catch (e) {
              return false;
            }
          }
        });
      } catch (e) {}
    }
    if (!URL.parse) {
      try {
        Object.defineProperty(URL, 'parse', {
          configurable: true,
          writable: true,
          value: function (url, base) {
            try {
              return new URL(url, base);
            } catch (e) {
              return null;
            }
          }
        });
      } catch (e) {}
    }
  }

  if (typeof RegExp !== 'undefined' && !RegExp.escape) {
    try {
      Object.defineProperty(RegExp, 'escape', {
        configurable: true,
        writable: true,
        value: function (value) {
          if (value === undefined) {
            throw new TypeError('RegExp.escape requires an argument');
          }
          return String(value).replace(/[\\^$.*+?()[\]{}|\/]/g, '\\$&');
        }
      });
    } catch (e) {}
  }

  if (typeof ArrayBuffer !== 'undefined' && ArrayBuffer.prototype) {
    if (!ArrayBuffer.prototype.transfer) {
      try {
        Object.defineProperty(ArrayBuffer.prototype, 'transfer', {
          configurable: true,
          writable: true,
          value: function (newLength) {
            var length = newLength === undefined ? this.byteLength : Math.max(0, Math.trunc(newLength) || 0);
            var target = new ArrayBuffer(length);
            var source = new Uint8Array(this);
            new Uint8Array(target).set(source.subarray(0, Math.min(length, source.length)));
            return target;
          }
        });
      } catch (e) {}
    }
    if (!ArrayBuffer.prototype.transferToFixedLength) {
      try {
        Object.defineProperty(ArrayBuffer.prototype, 'transferToFixedLength', {
          configurable: true,
          writable: true,
          value: function (newLength) {
            return ArrayBuffer.prototype.transfer.call(this, newLength);
          }
        });
      } catch (e) {}
    }
  }

  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function' && !crypto.randomUUID) {
    try {
      Object.defineProperty(crypto, 'randomUUID', {
        configurable: true,
        value: function () {
          var bytes = new Uint8Array(16);
          crypto.getRandomValues(bytes);
          bytes[6] = (bytes[6] & 0x0f) | 0x40;
          bytes[8] = (bytes[8] & 0x3f) | 0x80;
          var hex = '';
          for (var i = 0; i < 16; i++) {
            hex += (bytes[i] + 0x100).toString(16).slice(1);
            if (i === 3 || i === 5 || i === 7 || i === 9) hex += '-';
          }
          return hex;
        }
      });
    } catch (e) {}
  }
})();
