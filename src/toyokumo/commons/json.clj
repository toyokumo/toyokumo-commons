(ns toyokumo.commons.json
  (:require
   [camel-snake-kebab.core :as csk]
   [jsonista.core :as json]
   [schema.core :as s])
  (:import
   (com.fasterxml.jackson.databind
    ObjectMapper)
   (java.util.concurrent
    ConcurrentHashMap)))

(def ^:private max-cached-keys 10000)
(def ^:private max-cached-key-length 100)

(defn- cache-key-fn
  "Remember the results of key-fn, which is called for every key of every object.
  The keys to decode can come from anyone, so the cache must not grow without a limit:
  it is cleared when it is full, and long keys are not remembered."
  [key-fn]
  (let [cache (ConcurrentHashMap.)]
    (fn [k]
      (or (.get cache k)
          (let [converted (key-fn k)]
            (when (<= (count (str k)) max-cached-key-length)
              (when (<= max-cached-keys (.size cache))
                (.clear cache))
              (.put cache k converted))
            converted)))))

(def ^:dynamic *mapper*
  (json/object-mapper {:escape-non-ascii true
                       :encode-key-fn (cache-key-fn csk/->camelCaseString)
                       :decode-key-fn (cache-key-fn csk/->kebab-case-keyword)}))

(s/defn json-encode :- s/Str
  ([x :- s/Any]
   (json-encode *mapper* x))
  ([mapper :- ObjectMapper
    x :- s/Any]
   (json/write-value-as-string x mapper)))

(s/defn json-decode :- s/Any
  ([s :- s/Str]
   (json-decode *mapper* s))
  ([mapper :- ObjectMapper
    s :- s/Str]
   (json/read-value s mapper)))
