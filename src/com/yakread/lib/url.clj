(ns com.yakread.lib.url
  "WHATWG URL parsing and serialization (https://url.spec.whatwg.org/), so that resolving
   URLs gives the same results as `new URL(input, base).href` in JS. java.net.URI follows
   RFC 3986 and differs in many details (spaces, backslashes, default ports, IDNA...)."
  (:require
   [clojure.string :as str])
  (:import
   [java.net IDN]
   [java.nio.charset StandardCharsets]))

(def ^:private special-ports
  {"ftp" 21 "file" nil "http" 80 "https" 443 "ws" 80 "wss" 443})

(defn- special? [scheme] (contains? special-ports scheme))

(defn- c0-control? [^long c] (or (<= 0 c 0x1f)))

(defn- ascii-alpha? [^long c] (or (<= 0x41 c 0x5a) (<= 0x61 c 0x7a)))
(defn- ascii-digit? [^long c] (<= 0x30 c 0x39))
(defn- ascii-hex? [^long c] (or (ascii-digit? c) (<= 0x41 c 0x46) (<= 0x61 c 0x66)))
(defn- ascii-alphanumeric? [c] (or (ascii-alpha? c) (ascii-digit? c)))

(defn- c0-set? [^long c] (or (c0-control? c) (> c 0x7e)))
(defn- fragment-set? [^long c] (or (c0-set? c) (contains? #{0x20 0x22 0x3c 0x3e 0x60} c)))
(defn- query-set? [^long c] (or (c0-set? c) (contains? #{0x20 0x22 0x23 0x3c 0x3e} c)))
(defn- special-query-set? [^long c] (or (query-set? c) (= c 0x27)))
(defn- path-set? [^long c] (or (query-set? c) (contains? #{0x3f 0x5e 0x60 0x7b 0x7d} c)))
(defn- userinfo-set? [^long c]
  (or (path-set? c) (contains? #{0x2f 0x3a 0x3b 0x3d 0x40 0x5b 0x5c 0x5d 0x7c} c)))

(defn- percent-encode-cp
  "Percent-encodes code point c (UTF-8) if (in-set? c)."
  [^StringBuilder sb ^long c in-set?]
  (if (in-set? c)
    (doseq [b (.getBytes (String. (Character/toChars c)) StandardCharsets/UTF_8)]
      (.append sb (format "%%%02X" (bit-and b 0xff))))
    (.appendCodePoint sb (int c))))

(defn- percent-encode-str [^String s in-set?]
  (let [sb (StringBuilder.)]
    (.forEach (.codePoints s) (reify java.util.function.IntConsumer
                                (accept [_ c] (percent-encode-cp sb c in-set?))))
    (str sb)))

(defn- percent-decode-bytes ^bytes [^String s]
  (let [in (.getBytes s StandardCharsets/UTF_8)
        out (java.io.ByteArrayOutputStream.)
        n (alength in)]
    (loop [i 0]
      (when (< i n)
        (let [b (aget in i)]
          (if (and (= b 0x25) (< (+ i 2) n)
                   (ascii-hex? (aget in (+ i 1)))
                   (ascii-hex? (aget in (+ i 2))))
            (do (.write out (Integer/parseInt (String. in (int (inc i)) 2 StandardCharsets/US_ASCII) 16))
                (recur (+ i 3)))
            (do (.write out (int b))
                (recur (inc i)))))))
    (.toByteArray out)))

;; ---------------------------------------------------------------------------
;; Hosts

(defn- parse-ipv4-number
  "Returns [number validation-error?] or nil on failure."
  [^String s]
  (when-not (empty? s)
    (let [[radix s] (cond
                      (or (str/starts-with? s "0x") (str/starts-with? s "0X")) [16 (subs s 2)]
                      (and (> (count s) 1) (str/starts-with? s "0")) [8 (subs s 1)]
                      :else [10 s])]
      (if (empty? s)
        0
        (when (every? (fn [c]
                        (let [c (int c)]
                          (case (int radix)
                            16 (ascii-hex? c)
                            8 (<= 0x30 c 0x37)
                            10 (ascii-digit? c))))
                      s)
          (BigInteger. ^String s (int radix)))))))

(defn- ends-in-number? [^String s]
  (let [parts (vec (.split s "\\." -1))
        parts (if (and (= "" (peek parts)) (> (count parts) 1)) (pop parts) parts)
        last-part (peek parts)]
    (and (not= "" last-part)
         (or (every? #(ascii-digit? (int %)) last-part)
             (some? (parse-ipv4-number last-part))))))

(defn- parse-ipv4
  "Returns the IPv4 address as a long, or ::failure."
  [^String s]
  (let [parts (vec (.split s "\\." -1))
        parts (if (and (= "" (peek parts)) (> (count parts) 1)) (pop parts) parts)]
    (if (> (count parts) 4)
      ::failure
      (let [numbers (map parse-ipv4-number parts)]
        (if (some nil? numbers)
          ::failure
          (let [numbers (vec numbers)
                big-255 (biginteger 255)]
            (cond
              (some #(> (compare % big-255) 0) (butlast numbers)) ::failure
              (>= (compare (peek numbers) (.pow (biginteger 256) (- 5 (count numbers)))) 0) ::failure
              :else
              (let [ipv4 (reduce (fn [acc [i n]]
                                   (+ acc (* (long n) (long (Math/pow 256 (- 3 i))))))
                                 0
                                 (map-indexed vector (butlast numbers)))]
                (+ ipv4 (long (peek numbers)))))))))))

(defn- serialize-ipv4 [^long n]
  (str/join "." (for [shift [24 16 8 0]] (bit-and (bit-shift-right n shift) 0xff))))

(defn- parse-ipv6
  "Returns a vector of 8 pieces, or ::failure."
  [^String s]
  (let [cps (vec (.toArray (.codePoints s)))
        n (count cps)
        cp (fn [i] (if (< i n) (nth cps i) -1))
        address (int-array 8)]
    (loop [piece-index 0
           compress nil
           pointer (if (= (cp 0) 0x3a)
                     (if (not= (cp 1) 0x3a) -1 2)
                     0)
           compress-start? (= (cp 0) 0x3a)]
      (cond
        (= pointer -1) ::failure
        :else
        (let [[piece-index compress pointer] (if compress-start?
                                               [1 1 pointer]
                                               [piece-index compress pointer])]
          (letfn [(finish [piece-index compress]
                    (if (some? compress)
                      (let [swaps (- piece-index compress)]
                        (loop [pi 7 s swaps]
                          (when (and (not= pi 0) (> s 0))
                            (let [tmp (aget address pi)]
                              (aset address pi (aget address (+ compress s -1)))
                              (aset address (+ compress s -1) tmp))
                            (recur (dec pi) (dec s))))
                        (vec address))
                      (if (not= piece-index 8) ::failure (vec address))))]
            (loop [piece-index piece-index compress compress pointer pointer]
              (if (= -1 (cp pointer))
                (finish piece-index compress)
                (cond
                  (= piece-index 8) ::failure
                  (= (cp pointer) 0x3a)
                  (if (some? compress)
                    ::failure
                    (let [piece-index (inc piece-index)]
                      (recur piece-index piece-index (inc pointer))))
                  :else
                  (let [[value length pointer]
                        (loop [value 0 length 0 pointer pointer]
                          (if (and (< length 4) (ascii-hex? (cp pointer)))
                            (recur (+ (* value 16) (Character/digit (int (cp pointer)) 16)) (inc length) (inc pointer))
                            [value length pointer]))]
                    (cond
                      (= (cp pointer) 0x2e)
                      (if (or (= length 0) (> piece-index 6))
                        ::failure
                        (let [pointer (- pointer length)
                              result
                              (loop [numbers-seen 0 pointer pointer piece-index piece-index]
                                (if (= -1 (cp pointer))
                                  (if (not= numbers-seen 4) ::failure [piece-index])
                                  (let [pointer (if (> numbers-seen 0)
                                                  (if (and (= (cp pointer) 0x2e) (< numbers-seen 4))
                                                    (inc pointer)
                                                    -2)
                                                  pointer)]
                                    (if (or (= pointer -2) (not (ascii-digit? (cp pointer))))
                                      ::failure
                                      (let [r (loop [ipv4-piece nil pointer pointer]
                                                (if (ascii-digit? (cp pointer))
                                                  (let [number (- (cp pointer) 0x30)
                                                        ipv4-piece (cond
                                                                     (nil? ipv4-piece) number
                                                                     (= ipv4-piece 0) ::failure
                                                                     :else (+ (* ipv4-piece 10) number))]
                                                    (if (or (= ipv4-piece ::failure) (> ipv4-piece 255))
                                                      ::failure
                                                      (recur ipv4-piece (inc pointer))))
                                                  [ipv4-piece pointer]))]
                                        (if (= r ::failure)
                                          ::failure
                                          (let [[ipv4-piece pointer] r]
                                            (aset address piece-index
                                                  (int (+ (* (aget address piece-index) 0x100) ipv4-piece)))
                                            (let [numbers-seen (inc numbers-seen)
                                                  piece-index (if (or (= numbers-seen 2) (= numbers-seen 4))
                                                                (inc piece-index)
                                                                piece-index)]
                                              (recur numbers-seen pointer piece-index)))))))))]
                          (if (= result ::failure)
                            ::failure
                            (finish (first result) compress))))

                      (= (cp pointer) 0x3a)
                      (let [pointer (inc pointer)]
                        (if (= -1 (cp pointer))
                          ::failure
                          (do (aset address piece-index (int value))
                              (recur (inc piece-index) compress pointer))))

                      (not= -1 (cp pointer)) ::failure

                      :else
                      (do (aset address piece-index (int value))
                          (recur (inc piece-index) compress pointer)))))))))))))

(defn- serialize-ipv6 [pieces]
  (let [;; find the first longest run of 2+ zero pieces
        [compress-start _]
        (reduce (fn [[best-start best-len] i]
                  (if (and (zero? (nth pieces i))
                           (or (= i 0) (not (zero? (nth pieces (dec i))))))
                    (let [len (count (take-while zero? (drop i pieces)))]
                      (if (and (> len 1) (> len best-len)) [i len] [best-start best-len]))
                    [best-start best-len]))
                [nil 0]
                (range 8))
        sb (StringBuilder.)]
    (loop [i 0 ignore0 false]
      (when (< i 8)
        (cond
          (and ignore0 (zero? (nth pieces i))) (recur (inc i) true)
          (= compress-start i)
          (do (.append sb (if (= i 0) "::" ":"))
              (recur (inc i) true))
          :else
          (do (.append sb (Integer/toHexString (nth pieces i)))
              (when (not= i 7) (.append sb ":"))
              (recur (inc i) false)))))
    (str sb)))

(def ^:private forbidden-host-cps
  #{0x00 0x09 0x0a 0x0d 0x20 0x23 0x2f 0x3a 0x3c 0x3e 0x3f 0x40 0x5b 0x5c 0x5d 0x5e 0x7c})

(defn- forbidden-domain-cp? [c]
  (or (forbidden-host-cps c) (c0-control? c) (= c 0x25) (= c 0x7f)))

(defn- domain-to-ascii [^String domain]
  (try
    (let [lower (.toLowerCase domain java.util.Locale/ROOT)
          ascii (if (every? #(< (int %) 0x80) lower)
                  lower
                  (.toLowerCase (IDN/toASCII lower IDN/ALLOW_UNASSIGNED) java.util.Locale/ROOT))]
      (if (or (empty? ascii) (some #(forbidden-domain-cp? (int %)) ascii))
        ::failure
        ascii))
    (catch Exception _ ::failure)))

(defn- parse-host [^String input not-special?]
  (cond
    (str/starts-with? input "[")
    (if-not (str/ends-with? input "]")
      ::failure
      (let [r (parse-ipv6 (subs input 1 (dec (count input))))]
        (if (= r ::failure) ::failure (str "[" (serialize-ipv6 r) "]"))))

    not-special?
    (if (some #(and (forbidden-host-cps (int %))) input)
      ::failure
      (percent-encode-str input c0-set?))

    :else
    (let [domain (String. (percent-decode-bytes input) StandardCharsets/UTF_8)
          ascii (domain-to-ascii domain)]
      (cond
        (= ascii ::failure) ::failure
        (ends-in-number? ascii) (let [v (parse-ipv4 ascii)]
                                  (if (= v ::failure) ::failure (serialize-ipv4 v)))
        :else ascii))))

;; ---------------------------------------------------------------------------
;; Parsing

(defn- windows-drive-letter? [^String s]
  (and (= 2 (count s))
       (ascii-alpha? (int (.charAt s 0)))
       (#{\: \|} (.charAt s 1))))

(defn- normalized-windows-drive-letter? [^String s]
  (and (windows-drive-letter? s) (= \: (.charAt s 1))))

(defn- starts-with-windows-drive-letter? [cps pointer]
  (let [n (count cps)]
    (and (>= (- n pointer) 2)
         (ascii-alpha? (nth cps pointer))
         (#{0x3a 0x7c} (nth cps (inc pointer)))
         (or (= (- n pointer) 2)
             (#{0x2f 0x5c 0x3f 0x23} (nth cps (+ pointer 2)))))))

(defn- shorten-path [url]
  (let [path (:path url)]
    (if (and (= "file" (:scheme url))
             (= 1 (count path))
             (normalized-windows-drive-letter? (first path)))
      url
      (update url :path #(if (empty? %) % (pop %))))))

(defn- single-dot? [s] (#{"." "%2e" "%2E"} s))
(defn- double-dot? [s]
  (#{".." ".%2e" ".%2E" "%2e." "%2E." "%2e%2e" "%2E%2E" "%2e%2E" "%2E%2e"} s))

(defn- includes-credentials? [url]
  (or (not= "" (:username url)) (not= "" (:password url))))

(defn- trim-c0-space [^String s]
  (let [n (count s)
        start (loop [i 0] (if (and (< i n) (<= (int (.charAt s i)) 0x20)) (recur (inc i)) i))
        end (loop [i n] (if (and (> i start) (<= (int (.charAt s (dec i))) 0x20)) (recur (dec i)) i))]
    (subs s start end)))

(defn parse*
  "The basic URL parser. Returns a URL map or nil on failure."
  [^String input base]
  (let [input (-> (trim-c0-space input) (str/replace #"[\t\n\r]" ""))
        cps (vec (.toArray (.codePoints input)))
        n (count cps)
        cp (fn [i] (if (and (>= i 0) (< i n)) (nth cps i) -1))
        remaining-starts-with (fn [i s] (let [s-cps (vec (.toArray (.codePoints ^String s)))]
                                          (every? true? (map-indexed (fn [j c] (= (cp (+ i 1 j)) c)) s-cps))))
        url0 {:scheme "" :username "" :password "" :host nil :port nil
              :path [] :opaque-path nil :query nil :fragment nil}]
    (loop [state :scheme-start
           url url0
           pointer 0
           buffer ""
           at-sign-seen false
           inside-brackets false
           password-token-seen false]
      (let [c (cp pointer)
            ch (when (>= c 0) (String. (Character/toChars c)))
            next* (fn [& {:as changes}]
                    [(get changes :state state)
                     (get changes :url url)
                     (get changes :pointer (inc pointer))
                     (get changes :buffer buffer)
                     (get changes :at-sign-seen at-sign-seen)
                     (get changes :inside-brackets inside-brackets)
                     (get changes :password-token-seen password-token-seen)])
            result
            (case state
              :scheme-start
              (if (ascii-alpha? c)
                (next* :state :scheme :buffer (str/lower-case ch))
                (next* :state :no-scheme :pointer pointer))

              :scheme
              (cond
                (or (ascii-alphanumeric? c) (#{0x2b 0x2d 0x2e} c))
                (next* :buffer (str buffer (str/lower-case ch)))

                (= c 0x3a)
                (let [url (assoc url :scheme buffer)]
                  (cond
                    (= buffer "file")
                    (next* :url url :buffer "" :state :file)

                    (and (special? buffer) base (= (:scheme base) buffer))
                    (next* :url url :buffer "" :state :special-relative-or-authority)

                    (special? buffer)
                    (next* :url url :buffer "" :state :special-authority-slashes)

                    (= (cp (inc pointer)) 0x2f)
                    (next* :url url :buffer "" :state :path-or-authority :pointer (+ pointer 2))

                    :else
                    (next* :url (assoc url :opaque-path "") :buffer "" :state :opaque-path)))

                :else
                (next* :state :no-scheme :buffer "" :pointer 0))

              :no-scheme
              (cond
                (or (nil? base) (and (:opaque-path base) (not= c 0x23))) ::failure
                (and (:opaque-path base) (= c 0x23))
                (next* :url (assoc url :scheme (:scheme base) :opaque-path (:opaque-path base)
                                   :path [] :query (:query base) :fragment "")
                       :state :fragment)
                (not= (:scheme base) "file")
                (next* :state :relative :pointer pointer)
                :else
                (next* :state :file :pointer pointer))

              :special-relative-or-authority
              (if (and (= c 0x2f) (= (cp (inc pointer)) 0x2f))
                (next* :state :special-authority-ignore-slashes :pointer (+ pointer 2))
                (next* :state :relative :pointer pointer))

              :path-or-authority
              (if (= c 0x2f)
                (next* :state :authority)
                (next* :state :path :pointer pointer))

              :relative
              (let [url (assoc url :scheme (:scheme base))]
                (cond
                  (= c 0x2f) (next* :url url :state :relative-slash)
                  (and (special? (:scheme url)) (= c 0x5c)) (next* :url url :state :relative-slash)
                  :else
                  (let [url (assoc url :username (:username base) :password (:password base)
                                   :host (:host base) :port (:port base) :path (:path base)
                                   :query (:query base))]
                    (cond
                      (= c 0x3f) (next* :url (assoc url :query "") :state :query)
                      (= c 0x23) (next* :url (assoc url :fragment "") :state :fragment)
                      (not= c -1) (next* :url (-> url (assoc :query nil) shorten-path)
                                         :state :path :pointer pointer)
                      :else (next* :url url)))))

              :relative-slash
              (cond
                (and (special? (:scheme url)) (#{0x2f 0x5c} c))
                (next* :state :special-authority-ignore-slashes)
                (= c 0x2f) (next* :state :authority)
                :else (next* :url (assoc url :username (:username base) :password (:password base)
                                         :host (:host base) :port (:port base))
                             :state :path :pointer pointer))

              :special-authority-slashes
              (if (and (= c 0x2f) (= (cp (inc pointer)) 0x2f))
                (next* :state :special-authority-ignore-slashes :pointer (+ pointer 2))
                (next* :state :special-authority-ignore-slashes :pointer pointer))

              :special-authority-ignore-slashes
              (if (#{0x2f 0x5c} c)
                (next*)
                (next* :state :authority :pointer pointer))

              :authority
              (cond
                (= c 0x40)
                (let [buf (if at-sign-seen (str "%40" buffer) buffer)
                      [url pts] (reduce (fn [[url pts] code-point]
                                          (if (and (= code-point 0x3a) (not pts))
                                            [url true]
                                            (let [enc (percent-encode-str (String. (Character/toChars (int code-point))) userinfo-set?)]
                                              [(if pts
                                                 (update url :password str enc)
                                                 (update url :username str enc))
                                               pts])))
                                        [url password-token-seen]
                                        (.toArray (.codePoints ^String buf)))]
                  (next* :url url :buffer "" :at-sign-seen true :password-token-seen pts))

                (or (#{-1 0x2f 0x3f 0x23} c) (and (special? (:scheme url)) (= c 0x5c)))
                (if (and at-sign-seen (= buffer ""))
                  ::failure
                  (next* :state :host :buffer ""
                         :pointer (- pointer (count (.toArray (.codePoints ^String buffer))))))

                :else (next* :buffer (str buffer ch)))

              (:host :hostname)
              (cond
                (and (= c 0x3a) (not inside-brackets))
                (if (= buffer "")
                  ::failure
                  (let [host (parse-host buffer (not (special? (:scheme url))))]
                    (if (= host ::failure)
                      ::failure
                      (next* :url (assoc url :host host) :buffer "" :state :port))))

                (or (#{-1 0x2f 0x3f 0x23} c) (and (special? (:scheme url)) (= c 0x5c)))
                (cond
                  (and (special? (:scheme url)) (= buffer "")) ::failure
                  :else
                  (let [host (parse-host buffer (not (special? (:scheme url))))]
                    (if (= host ::failure)
                      ::failure
                      (next* :url (assoc url :host host) :buffer "" :state :path-start
                             :pointer pointer))))

                :else
                (next* :buffer (str buffer ch)
                       :inside-brackets (cond (= c 0x5b) true (= c 0x5d) false :else inside-brackets)))

              :port
              (cond
                (ascii-digit? c) (next* :buffer (str buffer ch))
                (or (#{-1 0x2f 0x3f 0x23} c) (and (special? (:scheme url)) (= c 0x5c)))
                (if (not= buffer "")
                  (let [port (BigInteger. ^String buffer)]
                    (if (> (compare port (biginteger 65535)) 0)
                      ::failure
                      (let [port (long port)]
                        (next* :url (assoc url :port (when-not (= port (get special-ports (:scheme url) -1)) port))
                               :buffer "" :state :path-start :pointer pointer))))
                  (next* :state :path-start :pointer pointer))
                :else ::failure)

              :file
              (let [url (assoc url :scheme "file" :host "")]
                (cond
                  (#{0x2f 0x5c} c) (next* :url url :state :file-slash)
                  (and base (= (:scheme base) "file"))
                  (let [url (assoc url :host (:host base) :path (:path base) :query (:query base))]
                    (cond
                      (= c 0x3f) (next* :url (assoc url :query "") :state :query)
                      (= c 0x23) (next* :url (assoc url :fragment "") :state :fragment)
                      (not= c -1)
                      (let [url (assoc url :query nil)
                            url (if-not (starts-with-windows-drive-letter? cps pointer)
                                  (shorten-path url)
                                  (assoc url :path []))]
                        (next* :url url :state :path :pointer pointer))
                      :else (next* :url url)))
                  :else (next* :url url :state :path :pointer pointer)))

              :file-slash
              (if (#{0x2f 0x5c} c)
                (next* :state :file-host)
                (let [url (if (and base (= (:scheme base) "file"))
                            (let [url (assoc url :host (:host base))]
                              (if (and (not (starts-with-windows-drive-letter? cps pointer))
                                       (seq (:path base))
                                       (normalized-windows-drive-letter? (first (:path base))))
                                (assoc url :path [(first (:path base))])
                                url))
                            url)]
                  (next* :url url :state :path :pointer pointer)))

              :file-host
              (if (#{-1 0x2f 0x5c 0x3f 0x23} c)
                (cond
                  (windows-drive-letter? buffer)
                  (next* :state :path :pointer pointer)
                  (= buffer "")
                  (next* :url (assoc url :host "") :state :path-start :pointer pointer)
                  :else
                  (let [host (parse-host buffer false)]
                    (if (= host ::failure)
                      ::failure
                      (next* :url (assoc url :host (if (= host "localhost") "" host))
                             :buffer "" :state :path-start :pointer pointer))))
                (next* :buffer (str buffer ch)))

              :path-start
              (cond
                (special? (:scheme url))
                (next* :state :path :pointer (if (#{0x2f 0x5c} c) (inc pointer) pointer))
                (= c 0x3f) (next* :url (assoc url :query "") :state :query)
                (= c 0x23) (next* :url (assoc url :fragment "") :state :fragment)
                (not= c -1) (next* :state :path :pointer (if (= c 0x2f) (inc pointer) pointer))
                :else (next*))

              :path
              (if (or (= c -1) (= c 0x2f)
                      (and (special? (:scheme url)) (= c 0x5c))
                      (#{0x3f 0x23} c))
                (let [url (cond
                            (double-dot? buffer)
                            (let [url (shorten-path url)]
                              (if (and (not= c 0x2f) (not (and (special? (:scheme url)) (= c 0x5c))))
                                (update url :path conj "")
                                url))

                            (and (single-dot? buffer)
                                 (not= c 0x2f)
                                 (not (and (special? (:scheme url)) (= c 0x5c))))
                            (update url :path conj "")

                            (not (single-dot? buffer))
                            (let [buffer (if (and (= (:scheme url) "file")
                                                  (empty? (:path url))
                                                  (windows-drive-letter? buffer))
                                           (str (subs buffer 0 1) ":")
                                           buffer)]
                              (update url :path conj buffer))

                            :else url)
                      url (cond-> url
                            (= c 0x3f) (assoc :query "")
                            (= c 0x23) (assoc :fragment ""))]
                  (next* :url url :buffer ""
                         :state (case (int c) 0x3f :query 0x23 :fragment :path)))
                (next* :buffer (str buffer (percent-encode-str ch path-set?))))

              :opaque-path
              (cond
                (= c 0x3f) (next* :url (assoc url :query "") :state :query)
                (= c 0x23) (next* :url (assoc url :fragment "") :state :fragment)
                (= c -1) (next*)
                :else (next* :url (update url :opaque-path str (percent-encode-str ch c0-set?))))

              :query
              (cond
                (= c 0x23) (next* :url (assoc url :fragment "") :state :fragment)
                (= c -1) (next*)
                :else (next* :url (update url :query str
                                          (percent-encode-str ch (if (special? (:scheme url))
                                                                   special-query-set?
                                                                   query-set?)))))

              :fragment
              (if (= c -1)
                (next*)
                (next* :url (update url :fragment str (percent-encode-str ch fragment-set?)))))]
        (cond
          (= result ::failure) nil
          (and (= c -1) (= (nth result 2) (inc pointer))) (nth result 1)
          :else
          (let [[state url pointer buffer at-sign-seen inside-brackets pts] result]
            (recur state url pointer buffer at-sign-seen inside-brackets pts)))))))

(defn serialize [{:keys [scheme username password host port path opaque-path query fragment] :as url}]
  (str scheme ":"
       (if (some? host)
         (str "//"
              (when (includes-credentials? url)
                (str username (when (not= "" password) (str ":" password)) "@"))
              host
              (when (some? port) (str ":" port)))
         (when (and (nil? opaque-path) (> (count path) 1) (= "" (first path)))
           "/."))
       (if (some? opaque-path)
         opaque-path
         (apply str (map #(str "/" %) path)))
       (when (some? query) (str "?" query))
       (when (some? fragment) (str "#" fragment))))

(defn parse
  "Parses input against base (a string or nil). Returns a URL map or nil on failure."
  [input & [base]]
  (let [base (if (string? base) (parse* base nil) base)]
    (when-not (and (some? base) (nil? base))
      (parse* input base))))

(defn href
  "Like `new URL(input, base).href`. Returns nil if parsing fails (where JS would throw)."
  [input & [base]]
  (if (some? base)
    (when-some [base-url (parse* base nil)]
      (some-> (parse* input base-url) serialize))
    (some-> (parse* input nil) serialize)))
