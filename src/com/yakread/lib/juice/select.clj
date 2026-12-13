(ns com.yakread.lib.juice.select
  "CSS selector matching for com.yakread.lib.juice.html nodes, the way cheerio 1.0.0-rc.10
   does it: a port of css-what 6.2.2 (parsing), css-select 4.3.0 (compiling) with nth-check
   2.1.1, and cheerio-select 1.6.0 (jQuery-style positional pseudo-classes).

   css-what, css-select, nth-check and cheerio-select are Copyright (c) Felix Böhm, under
   the BSD 2-Clause license."
  (:require
   [clojure.string :as str]
   [com.yakread.lib.juice.html :as html])
  (:import
   [java.util ArrayList]
   [java.util.regex Pattern]))

;; ---------------------------------------------------------------------------
;; Helpers

(def ^:private js-ws-class
  "[\\t\\n\\x{B}\\f\\r \\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}]")

(defn- js-lower [^String s] (.toLowerCase s java.util.Locale/ROOT))

(defn- js-trim [^String s]
  (str/replace s (re-pattern (str "^" js-ws-class "+|" js-ws-class "+\\z")) ""))

(defn- error [msg] (ex-info msg {:type ::error}))

(defn true-func [_] true)
(defn false-func [_] false)

;; ---------------------------------------------------------------------------
;; css-what: parsing

(def ^:private re-name
  (Pattern/compile
   (str "^[^\\\\#]?(?:\\\\(?:[\\da-f]{1,6}" js-ws-class "?|[^\\n\\r\\x{2028}\\x{2029}])"
        "|[\\w\\-\\x{b0}-\\x{FFFF}\\x{10000}-\\x{10FFFF}])+")))

(def ^:private re-escape
  (Pattern/compile (str "\\\\([\\da-f]{1,6}" js-ws-class "?|(" js-ws-class ")|[^\\n\\r\\x{2028}\\x{2029}])")
                   Pattern/CASE_INSENSITIVE))

(defn- js-parse-hex
  "parseInt(s, 16), nil for NaN."
  [^String s]
  (when-some [d (re-find #"^[0-9a-fA-F]+" (js-trim s))]
    (Long/parseLong (subs d 0 (min (count d) 15)) 16)))

(defn- unescape-css [^String s]
  (let [m (.matcher ^Pattern re-escape s)
        sb (StringBuffer.)]
    (while (.find m)
      (let [escaped (.group m 1)
            escaped-ws (.group m 2)
            v (js-parse-hex escaped)
            high (when v (- v 0x10000))
            r (cond
                (or (nil? v) escaped-ws) escaped
                (neg? high) (str (char (bit-and (+ high 0x10000) 0xFFFF)))
                :else (str (char (bit-and (bit-or (bit-shift-right high 10) 0xD800) 0xFFFF))
                           (char (bit-and (bit-or (bit-and high 0x3FF) 0xDC00) 0xFFFF))))]
        (.appendReplacement m sb (java.util.regex.Matcher/quoteReplacement r))))
    (.appendTail m sb)
    (str sb)))

(def ^:private action-types
  {\~ "element" \^ "start" \$ "end" \* "any" \! "not" \| "hyphen"})

(def ^:private unpack-pseudos #{"has" "not" "matches" "is" "where" "host" "host-context"})

(def ^:private traversal-types
  #{"adjacent" "child" "descendant" "parent" "sibling" "column-combinator"})

(defn traversal? [t] (contains? traversal-types (:type t)))

(defn- css-ws? [c] (contains? #{32 9 10 12 13} c))
(defn- quote? [c] (or (= c 39) (= c 34)))

(declare parse-selector)

(defn parse
  "css-what's parse: a vector of selectors, each a vector of tokens."
  [^String selector]
  (let [subselects (ArrayList.)
        end-index (parse-selector subselects selector 0)]
    (when (< end-index (count selector))
      (throw (error (str "Unmatched selector: " (subs selector end-index)))))
    (mapv vec subselects)))

(defn- parse-selector [^ArrayList subselects ^String selector selector-index]
  (let [n (count selector)
        idx (volatile! selector-index)
        tokens (volatile! [])
        code-at (fn [i] (if (and (>= i 0) (< i n)) (int (.charAt selector (int i))) -1))
        get-name (fn [offset]
                   (let [m (re-matcher re-name (subs selector (min n (+ @idx offset))))]
                     (when-not (.find m)
                       (throw (error (str "Expected name, found " (subs selector (min n @idx))))))
                     (let [name (.group m)]
                       (vswap! idx + offset (count name))
                       (unescape-css name))))
        strip-whitespace (fn [offset]
                           (vswap! idx + offset)
                           (while (and (< @idx n) (css-ws? (code-at @idx)))
                             (vswap! idx inc)))
        escaped? (fn [pos]
                   (loop [pos (dec pos) slashes 0]
                     (if (= 92 (code-at pos))
                       (recur (dec pos) (inc slashes))
                       (odd? slashes))))
        read-value-with-parenthesis
        (fn []
          (vswap! idx inc)
          (let [start @idx
                counter (loop [counter 1]
                          (if (and (pos? counter) (< @idx n))
                            (let [c (code-at @idx)
                                  counter (cond
                                            (and (= c 40) (not (escaped? @idx))) (inc counter)
                                            (and (= c 41) (not (escaped? @idx))) (dec counter)
                                            :else counter)]
                              (vswap! idx inc)
                              (recur counter))
                            counter))]
            (when (pos? counter)
              (throw (error "Parenthesis not matched")))
            (unescape-css (subs selector start (dec @idx)))))
        ensure-not-traversal (fn []
                               (when (and (seq @tokens) (traversal? (peek @tokens)))
                                 (throw (error "Did not expect successive traversals."))))
        add-traversal (fn [type]
                        (if (and (seq @tokens) (= "descendant" (:type (peek @tokens))))
                          (vswap! tokens #(conj (pop %) {:type type}))
                          (do (ensure-not-traversal)
                              (vswap! tokens conj {:type type}))))
        add-special-attribute (fn [name action]
                                (vswap! tokens conj {:type "attribute" :name name :action action
                                                     :value (get-name 1) :namespace nil
                                                     :ignore-case "quirks"}))
        finalize-subselector (fn []
                               (when (and (seq @tokens) (= "descendant" (:type (peek @tokens))))
                                 (vswap! tokens pop))
                               (when (empty? @tokens)
                                 (throw (error "Empty sub-selector")))
                               (.add subselects @tokens))]
    (strip-whitespace 0)
    (if (= n @idx)
      @idx
      (do
        (loop []
          (when (< @idx n)
            (let [first-char (code-at @idx)
                  continue?
                  (case (int first-char)
                    (32 9 10 12 13)
                    (do (when (or (empty? @tokens) (not= "descendant" (:type (first @tokens))))
                          (ensure-not-traversal)
                          (vswap! tokens conj {:type "descendant"}))
                        (strip-whitespace 1)
                        true)
                    62 (do (add-traversal "child") (strip-whitespace 1) true)
                    60 (do (add-traversal "parent") (strip-whitespace 1) true)
                    126 (do (add-traversal "sibling") (strip-whitespace 1) true)
                    43 (do (add-traversal "adjacent") (strip-whitespace 1) true)
                    46 (do (add-special-attribute "class" "element") true)
                    35 (do (add-special-attribute "id" "equals") true)
                    91
                    (do
                      (strip-whitespace 1)
                      (let [[name namespace]
                            (cond
                              (= 124 (code-at @idx)) [(get-name 1) nil]
                              (.startsWith selector "*|" (int @idx)) [(get-name 2) "*"]
                              :else (let [name (get-name 0)]
                                      (if (and (= 124 (code-at @idx))
                                               (not= 61 (code-at (inc @idx))))
                                        [(get-name 1) name]
                                        [name nil])))
                            _ (strip-whitespace 0)
                            possible-action (when (>= (code-at @idx) 0)
                                              (action-types (char (code-at @idx))))
                            action (cond
                                     possible-action
                                     (do (when (not= 61 (code-at (inc @idx)))
                                           (throw (error "Expected `=`")))
                                         (strip-whitespace 2)
                                         possible-action)
                                     (= 61 (code-at @idx))
                                     (do (strip-whitespace 1) "equals")
                                     :else "exists")
                            [value ignore-case]
                            (if (= action "exists")
                              ["" nil]
                              (let [value
                                    (if (quote? (code-at @idx))
                                      (let [q (code-at @idx)
                                            section-end (loop [e (inc @idx)]
                                                          (if (and (< e n)
                                                                   (or (not= q (code-at e)) (escaped? e)))
                                                            (recur (inc e))
                                                            e))]
                                        (when (not= q (code-at section-end))
                                          (throw (error "Attribute value didn't end")))
                                        (let [v (unescape-css (subs selector (inc @idx) section-end))]
                                          (vreset! idx (inc section-end))
                                          v))
                                      (let [start @idx]
                                        (while (and (< @idx n)
                                                    (or (and (not (css-ws? (code-at @idx)))
                                                             (not= 93 (code-at @idx)))
                                                        (escaped? @idx)))
                                          (vswap! idx inc))
                                        (unescape-css (subs selector start @idx))))
                                    _ (strip-whitespace 0)
                                    force-ignore (bit-or (code-at @idx) 0x20)
                                    ignore-case (cond
                                                  (= force-ignore 115) (do (strip-whitespace 1) false)
                                                  (= force-ignore 105) (do (strip-whitespace 1) true)
                                                  :else nil)]
                                [value ignore-case]))]
                        (when (not= 93 (code-at @idx))
                          (throw (error "Attribute selector didn't terminate")))
                        (vswap! idx inc)
                        (vswap! tokens conj {:type "attribute" :name name :action action
                                             :value value :namespace namespace
                                             :ignore-case ignore-case})
                        true))
                    58
                    (if (= 58 (code-at (inc @idx)))
                      (let [name (js-lower (get-name 2))
                            data (when (= 40 (code-at @idx))
                                   (read-value-with-parenthesis))]
                        (vswap! tokens conj {:type "pseudo-element" :name name :data data})
                        true)
                      (let [name (js-lower (get-name 1))
                            data (when (= 40 (code-at @idx))
                                   (if (unpack-pseudos name)
                                     (do
                                       (when (quote? (code-at (inc @idx)))
                                         (throw (error (str "Pseudo-selector " name " cannot be quoted"))))
                                       (let [sub (ArrayList.)]
                                         (vreset! idx (parse-selector sub selector (inc @idx)))
                                         (when (not= 41 (code-at @idx))
                                           (throw (error (str "Missing closing parenthesis in :" name " (" selector ")"))))
                                         (vswap! idx inc)
                                         (mapv vec sub)))
                                     (let [data (read-value-with-parenthesis)
                                           data (if (#{"contains" "icontains"} name)
                                                  (let [q (if (pos? (count data)) (int (.charAt ^String data 0)) -1)]
                                                    (if (and (= q (if (pos? (count data)) (int (.charAt ^String data (dec (count data)))) -2))
                                                             (quote? q))
                                                      (subs data 1 (max 1 (dec (count data))))
                                                      data))
                                                  data)]
                                       (unescape-css data))))]
                        (vswap! tokens conj {:type "pseudo" :name name :data data})
                        true))
                    44 (do (finalize-subselector)
                           (vreset! tokens [])
                           (strip-whitespace 1)
                           true)
                    (if (.startsWith selector "/*" (int @idx))
                      (let [end-index (.indexOf selector "*/" (int (+ @idx 2)))]
                        (when (neg? end-index)
                          (throw (error "Comment was not terminated")))
                        (vreset! idx (+ end-index 2))
                        (when (empty? @tokens)
                          (strip-whitespace 0))
                        true)
                      (let [name (cond
                                   (= first-char 42) (do (vswap! idx inc) "*")
                                   (= first-char 124) (if (= 124 (code-at (inc @idx)))
                                                        ::column
                                                        "")
                                   (re-find re-name (subs selector @idx)) (get-name 0)
                                   :else ::break)]
                        (cond
                          (= name ::break) false
                          (= name ::column) (do (add-traversal "column-combinator")
                                                (strip-whitespace 2)
                                                true)
                          :else
                          (let [[namespace name]
                                (if (and (= 124 (code-at @idx)) (not= 124 (code-at (inc @idx))))
                                  (if (= 42 (code-at (inc @idx)))
                                    (do (vswap! idx + 2) [name "*"])
                                    [name (get-name 1)])
                                  [nil name])]
                            (vswap! tokens conj (if (= name "*")
                                                  {:type "universal" :namespace namespace}
                                                  {:type "tag" :name name :namespace namespace}))
                            true)))))]
              (when continue? (recur)))))
        (finalize-subselector)
        @idx))))

;; ---------------------------------------------------------------------------
;; nth-check

(defn- nth-parse [formula]
  (when (nil? formula)
    (throw (error "Cannot read properties of null (reading 'trim')")))
  (let [formula (js-lower (js-trim formula))
        n (count formula)]
    (cond
      (= formula "even") [2 0]
      (= formula "odd") [2 1]
      :else
      (let [idx (volatile! 0)
            read-sign (fn []
                        (cond
                          (and (< @idx n) (= \- (.charAt ^String formula (int @idx)))) (do (vswap! idx inc) -1)
                          (and (< @idx n) (= \+ (.charAt ^String formula (int @idx)))) (do (vswap! idx inc) 1)
                          :else 1))
            read-number (fn []
                          (let [start @idx]
                            (loop [v 0]
                              (if (and (< @idx n) (Character/isDigit (.charAt ^String formula (int @idx)))
                                       (<= (int \0) (int (.charAt ^String formula (int @idx))) (int \9)))
                                (let [d (- (int (.charAt ^String formula (int @idx))) (int \0))]
                                  (vswap! idx inc)
                                  (recur (+ (* v 10) d)))
                                (when (not= @idx start) v)))))
            skip-ws (fn [] (while (and (< @idx n) (css-ws? (int (.charAt ^String formula (int @idx)))))
                             (vswap! idx inc)))
            sign (read-sign)
            number (read-number)
            [a sign number]
            (if (and (< @idx n) (= \n (.charAt ^String formula (int @idx))))
              (do (vswap! idx inc)
                  (let [a (* sign (or number 1))]
                    (skip-ws)
                    (if (< @idx n)
                      (let [sign (read-sign)]
                        (skip-ws)
                        [a sign (read-number)])
                      [a 0 0])))
              [0 sign number])]
        (when (or (nil? number) (< @idx n))
          (throw (error (str "n-th rule couldn't be parsed ('" formula "')"))))
        [a (* sign number)]))))

(defn- nth-compile [[a b]]
  (let [b (dec b)]
    (cond
      (and (< b 0) (<= a 0)) false-func
      (= a -1) (fn [index] (<= index b))
      (= a 0) (fn [index] (= index b))
      (= a 1) (if (< b 0) true-func (fn [index] (>= index b)))
      :else (let [abs-a (Math/abs (long a))
                  b-mod (mod b abs-a)]
              (if (> a 1)
                (fn [index] (and (>= index b) (= (mod index abs-a) b-mod)))
                (fn [index] (and (<= index b) (= (mod index abs-a) b-mod))))))))

(defn- nth-check [formula] (nth-compile (nth-parse formula)))

;; ---------------------------------------------------------------------------
;; css-select

(defn- get-attribute-value [n name]
  (when-some [a (html/attribs n)] (.get a name)))

(defn- has-attrib? [n name]
  (when-some [a (html/attribs n)] (some? (.get a name))))

(def ^:private procedure
  {"universal" 50 "tag" 30 "attribute" 1 "pseudo" 0 "pseudo-element" 0
   "column-combinator" -1 "descendant" -1 "child" -1 "parent" -1 "sibling" -1
   "adjacent" -1 "_flexibleDescendant" -1})

(def ^:private attribute-procedure
  {"exists" 10 "equals" 8 "not" 7 "start" 6 "end" 6 "any" 5 "hyphen" 4 "element" 4})

(defn- get-procedure [token]
  (case (:type token)
    "attribute"
    (let [proc (attribute-procedure (:action token))
          proc (if (and (= proc 8) (= "id" (:name token))) 9 proc)]
      (if (and (:ignore-case token) (not (false? (:ignore-case token))))
        (bit-shift-right proc 1)
        proc))

    "pseudo"
    (let [data (:data token)]
      (cond
        (or (nil? data) (= "" data)) 3
        (#{"has" "contains"} (:name token)) 0
        (vector? data)
        (let [proc (reduce (fn [proc sub]
                             (if (not= 1 (count sub))
                               proc
                               (let [cur (get-procedure (first sub))]
                                 (cond
                                   (= cur 0) (reduced 0)
                                   (> cur proc) cur
                                   :else proc))))
                           0
                           data)]
          (if (and (> (count data) 1) (> proc 0)) (dec proc) proc))
        :else 1))

    (procedure (:type token))))

(defn- sort-by-procedure [rules]
  (let [arr (object-array rules)
        procs (long-array (map get-procedure rules))]
    (doseq [i (range 1 (alength arr))]
      (let [proc-new (aget procs i)]
        (when-not (neg? proc-new)
          (loop [j (dec i)]
            (when (and (>= j 0) (< proc-new (aget procs j)))
              (let [token (aget arr (inc j))]
                (aset arr (inc j) (aget arr j))
                (aset arr j token)
                (aset procs (inc j) (aget procs j))
                (aset procs j proc-new))
              (recur (dec j)))))))
    (vec arr)))

(def ^:private case-insensitive-attributes
  #{"accept" "accept-charset" "align" "alink" "axis" "bgcolor" "charset" "checked" "clear"
    "codetype" "color" "compact" "declare" "defer" "dir" "direction" "disabled" "enctype"
    "face" "frame" "hreflang" "http-equiv" "lang" "language" "link" "media" "method"
    "multiple" "nohref" "noresize" "noshade" "nowrap" "readonly" "rel" "rev" "rules"
    "scope" "scrolling" "selected" "shape" "target" "text" "type" "valign" "valuetype"
    "vlink"})

(defn- ignore-case? [{:keys [ignore-case name]} options]
  (cond
    (boolean? ignore-case) ignore-case
    (= ignore-case "quirks") (boolean (:quirks-mode options))
    :else (and (not (:xml-mode options)) (contains? case-insensitive-attributes name))))

(defn- js-substr-prefix [^String s len]
  (subs s 0 (min len (count s))))

(defn- attribute-rule [next* {:keys [name ^String value action] :as data} options]
  (let [ic (ignore-case? data options)
        len (count value)]
    (case action
      "equals"
      (if ic
        (let [value (js-lower value)]
          (fn [elem]
            (let [attr (get-attribute-value elem name)]
              (and (some? attr) (= (count attr) (count value)) (= (js-lower attr) value)
                   (next* elem)))))
        (fn [elem] (and (= value (get-attribute-value elem name)) (next* elem))))

      "hyphen"
      (let [value (if ic (js-lower value) value)]
        (fn [elem]
          (let [^String attr (get-attribute-value elem name)]
            (and (some? attr)
                 (or (= (count attr) len) (and (> (count attr) len) (= \- (.charAt attr (int len)))))
                 (= (cond-> (js-substr-prefix attr len) ic js-lower) value)
                 (next* elem)))))

      "element"
      (if (re-find (re-pattern js-ws-class) value)
        false-func
        (let [regex (Pattern/compile (str "(?:^|" js-ws-class ")" (Pattern/quote value) "(?:\\z|" js-ws-class ")")
                                     (if ic (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE) 0))]
          (fn [elem]
            (let [attr (get-attribute-value elem name)]
              (and (some? attr) (>= (count attr) len) (re-find regex attr) (next* elem))))))

      "exists"
      (fn [elem] (and (has-attrib? elem name) (next* elem)))

      "start"
      (cond
        (zero? len) false-func
        ic (let [value (js-lower value)]
             (fn [elem]
               (let [attr (get-attribute-value elem name)]
                 (and (some? attr) (>= (count attr) len)
                      (= (js-lower (js-substr-prefix attr len)) value)
                      (next* elem)))))
        :else (fn [elem]
                (let [^String attr (get-attribute-value elem name)]
                  (and (some? attr) (.startsWith attr value) (next* elem)))))

      "end"
      (cond
        (zero? len) false-func
        ic (let [value (js-lower value)]
             (fn [elem]
               (let [^String attr (get-attribute-value elem name)]
                 (and (some? attr)
                      (= (js-lower (subs attr (max 0 (- (count attr) len)))) value)
                      (next* elem)))))
        :else (fn [elem]
                (let [^String attr (get-attribute-value elem name)]
                  (and (some? attr) (.endsWith attr value) (next* elem)))))

      "any"
      (cond
        (= value "") false-func
        ic (let [regex (Pattern/compile (Pattern/quote value)
                                        (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE))]
             (fn [elem]
               (let [attr (get-attribute-value elem name)]
                 (and (some? attr) (>= (count attr) len) (re-find regex attr) (next* elem)))))
        :else (fn [elem]
                (let [^String attr (get-attribute-value elem name)]
                  (and (some? attr) (.contains attr value) (next* elem)))))

      "not"
      (cond
        (= value "") (fn [elem]
                       (and (not-empty (get-attribute-value elem name))
                            (next* elem)))
        ic (let [value (js-lower value)]
             (fn [elem]
               (let [attr (get-attribute-value elem name)]
                 (and (or (nil? attr) (not= (count attr) (count value)) (not= (js-lower attr) value))
                      (next* elem)))))
        :else (fn [elem] (and (not= value (get-attribute-value elem name)) (next* elem)))))))

(defn- index-of-identical [coll x]
  (loop [i 0 s (seq coll)]
    (cond
      (nil? s) -1
      (identical? (first s) x) i
      :else (recur (inc i) (next s)))))

(defn- child-func [next*]
  (fn [elem]
    (let [p (html/parent elem)]
      (and (some? p) (html/tag? p) (next* elem)))))

(defn- nth-filter [next* rule from-end? of-type?]
  (let [func (nth-check rule)]
    (cond
      (identical? func false-func) false-func
      (identical? func true-func) (child-func next*)
      :else
      (fn [elem]
        (let [sibs (vec (html/siblings elem))
              sibs (if from-end? (rseq sibs) sibs)
              pos (reduce (fn [pos s]
                            (cond
                              (identical? s elem) (reduced pos)
                              (and (html/tag? s)
                                   (or (not of-type?) (= (html/node-name s) (html/node-name elem))))
                              (inc pos)
                              :else pos))
                          0
                          sibs)]
          (and (func pos) (next* elem)))))))

(defn- root-filter [next*]
  (fn [elem]
    (let [p (html/parent elem)]
      (and (or (nil? p) (not (html/tag? p))) (next* elem)))))

(def ^:private filters
  {"contains" (fn [next* text _ _]
                (let [text (str text)]
                  (fn [elem] (and (next* elem) (str/includes? (html/get-text elem) text)))))
   "icontains" (fn [next* text _ _]
                 (let [itext (js-lower (str text))]
                   (fn [elem] (and (next* elem) (str/includes? (js-lower (html/get-text elem)) itext)))))
   "nth-child" (fn [next* rule _ _] (nth-filter next* rule false false))
   "nth-last-child" (fn [next* rule _ _] (nth-filter next* rule true false))
   "nth-of-type" (fn [next* rule _ _] (nth-filter next* rule false true))
   "nth-last-of-type" (fn [next* rule _ _] (nth-filter next* rule true true))
   "root" (fn [next* _ _ _] (root-filter next*))
   "scope" (fn [next* _ _ context]
             (cond
               (empty? context) (root-filter next*)
               ;; context can be :has's placeholder array, which changes as it runs.
               (= 1 (count context)) (fn [elem] (and (identical? (first context) elem) (next* elem)))
               :else (fn [elem] (and (>= (index-of-identical context elem) 0) (next* elem)))))
   "hover" (fn [_ _ _ _] false-func)
   "visited" (fn [_ _ _ _] false-func)
   "active" (fn [_ _ _ _] false-func)})

(defn- scan-siblings
  "Walks elem's siblings (backwards if from-end?): true if it reaches elem before an
   element for which (stop? element) is true."
  [elem from-end? stop?]
  (let [sibs (vec (html/siblings elem))]
    (loop [s (seq (if from-end? (rseq sibs) sibs))]
      (cond
        (nil? s) false
        (identical? (first s) elem) true
        (and (html/tag? (first s)) (stop? (first s))) false
        :else (recur (next s))))))

(def ^:private pseudos
  {"empty" (fn [elem]
             (not (some #(or (html/tag? %) (not= "" (html/get-text %)))
                        (or (html/children elem) []))))
   "first-child" (fn [elem]
                   (identical? elem (first (filter html/tag? (html/siblings elem)))))
   "last-child" (fn [elem] (scan-siblings elem true (constantly true)))
   "first-of-type" (fn [elem]
                     (scan-siblings elem false #(= (html/node-name %) (html/node-name elem))))
   "last-of-type" (fn [elem]
                    (scan-siblings elem true #(= (html/node-name %) (html/node-name elem))))
   "only-of-type" (fn [elem]
                    (every? #(or (identical? elem %) (not (html/tag? %))
                                 (not= (html/node-name %) (html/node-name elem)))
                            (html/siblings elem)))
   "only-child" (fn [elem]
                  (every? #(or (identical? elem %) (not (html/tag? %)))
                          (html/siblings elem)))})

(def ^:private aliases
  {"any-link" ":is(a, area, link)[href]"
   "link" ":any-link:not(:visited)"
   "disabled" ":is(\n        :is(button, input, select, textarea, optgroup, option)[disabled],\n        optgroup[disabled] > option,\n        fieldset[disabled]:not(fieldset[disabled] legend:first-of-type *)\n    )"
   "enabled" ":not(:disabled)"
   "checked" ":is(:is(input[type=radio], input[type=checkbox])[checked], option:selected)"
   "required" ":is(input, select, textarea)[required]"
   "optional" ":is(input, select, textarea):not([required])"
   "selected" "option:is([selected], select:not([multiple]):not(:has(> option[selected])) > :first-of-type)"
   "checkbox" "[type=checkbox]"
   "file" "[type=file]"
   "password" "[type=password]"
   "radio" "[type=radio]"
   "reset" "[type=reset]"
   "image" "[type=image]"
   "submit" "[type=submit]"
   "parent" ":not(:empty)"
   "header" ":is(h1, h2, h3, h4, h5, h6)"
   "button" ":is(button, input[type=button])"
   "input" ":is(input, textarea, select, button)"
   "text" "input:is(:not([type!='']), [type=text])"})

(declare compile-token)

(def ^:private placeholder-element (Object.))

(defn- ensure-is-tag [next*]
  (if (identical? next* false-func)
    false-func
    (fn [elem] (and (html/tag? elem) (next* elem)))))

(defn- next-siblings [elem]
  (let [sibs (vec (html/siblings elem))]
    (if (<= (count sibs) 1)
      []
      (let [i (index-of-identical sibs elem)]
        (if (or (neg? i) (= i (dec (count sibs))))
          []
          (filterv html/tag? (subvec sibs (inc i))))))))

(defn- sub-options [options]
  {:xml-mode (boolean (:xml-mode options))})

(defn- is-subselect [next* token options context]
  (let [[func] (compile-token token (sub-options options) context)]
    (fn [elem] (and (func elem) (next* elem)))))

(def ^:private subselects
  {"is" is-subselect
   "matches" is-subselect
   "where" is-subselect
   "not" (fn [next* token options context]
           (let [[func] (compile-token token (sub-options options) context)]
             (cond
               (identical? func false-func) next*
               (identical? func true-func) false-func
               :else (fn [elem] (and (not (func elem)) (next* elem))))))
   "has" (fn [next* subselect options _context]
           (let [context (when (some #(some traversal? %) subselect)
                           (object-array [placeholder-element]))
                 [compiled should-test-next-siblings] (compile-token subselect (sub-options options) context)]
             (cond
               (identical? compiled false-func) false-func
               (identical? compiled true-func)
               (fn [elem] (and (some html/tag? (or (html/children elem) [])) (next* elem)))
               :else
               (let [has-element (ensure-is-tag compiled)]
                 (if context
                   (fn [elem]
                     (aset ^objects context 0 elem)
                     (let [childs (vec (or (html/children elem) []))
                           next-elements (if should-test-next-siblings
                                           (into childs (next-siblings elem))
                                           childs)]
                       (and (next* elem)
                            (boolean (some #(some has-element (html/descendants-and-self [%]))
                                           next-elements)))))
                   (fn [elem]
                     (and (next* elem)
                          (boolean (some #(some has-element (html/descendants-and-self [%]))
                                         (vec (or (html/children elem) [])))))))))))})

(defn- compile-pseudo-selector [next* {:keys [name data]} options context]
  (cond
    (vector? data)
    (if-some [f (subselects name)]
      (f next* data options context)
      (throw (error (str "subselects_1.subselects[name] is not a function"))))

    (contains? aliases name)
    (do (when (some? data)
          (throw (error (str "Pseudo " name " doesn't have any arguments"))))
        (is-subselect next* (parse (aliases name)) options context))

    (contains? filters name)
    ((filters name) next* data options context)

    (contains? pseudos name)
    (let [pseudo (pseudos name)]
      (when (some? data)
        (throw (error (str "pseudo-selector :" name " doesn't have any arguments"))))
      (if (identical? next* true-func)
        (fn [elem] (pseudo elem))
        (fn [elem] (and (pseudo elem) (next* elem)))))

    :else (throw (error (str "unmatched pseudo-class :" name)))))

(defn- compile-general-selector [next* selector options context]
  (case (:type selector)
    "pseudo-element" (throw (error "Pseudo-elements are not supported by css-select"))
    "column-combinator" (throw (error "Column combinators are not yet supported by css-select"))
    "attribute" (do (when (some? (:namespace selector))
                      (throw (error "Namespaced attributes are not yet supported by css-select")))
                    (attribute-rule next* (update selector :name js-lower) options))
    "pseudo" (compile-pseudo-selector next* selector options context)
    "tag" (do (when (some? (:namespace selector))
                (throw (error "Namespaced tag names are not yet supported by css-select")))
              (let [name (js-lower (:name selector))]
                (fn [elem] (and (= name (html/node-name elem)) (next* elem)))))
    "descendant" (fn [elem]
                   (loop [current (html/parent elem)]
                     (cond
                       (nil? current) false
                       (and (html/tag? current) (next* current)) true
                       :else (recur (html/parent current)))))
    "_flexibleDescendant" (fn [elem]
                            (loop [current elem]
                              (cond
                                (nil? current) false
                                (and (html/tag? current) (next* current)) true
                                :else (recur (html/parent current)))))
    "parent" (fn [elem]
               (boolean (some #(and (html/tag? %) (next* %)) (vec (or (html/children elem) [])))))
    "child" (fn [elem]
              (let [p (html/parent elem)]
                (boolean (and (some? p) (html/tag? p) (next* p)))))
    "sibling" (fn [elem]
                (loop [sibs (seq (vec (html/siblings elem)))]
                  (cond
                    (nil? sibs) false
                    (identical? (first sibs) elem) false
                    (and (html/tag? (first sibs)) (next* (first sibs))) true
                    :else (recur (next sibs)))))
    "adjacent" (fn [elem]
                 (let [prev (loop [p (html/prev-sibling elem)]
                              (if (and (some? p) (not (html/tag? p)))
                                (recur (html/prev-sibling p))
                                p))]
                   (boolean (and (some? prev) (next* prev)))))
    "universal" (do (when (and (some? (:namespace selector)) (not= "*" (:namespace selector)))
                      (throw (error "Namespaced universal selectors are not yet supported by css-select")))
                    next*)))

(def ^:private scope-token {:type "pseudo" :name "scope" :data nil})

(defn- includes-scope-pseudo? [t]
  (and (= "pseudo" (:type t))
       (or (= "scope" (:name t))
           (and (vector? (:data t))
                (some #(some includes-scope-pseudo? %) (:data t))))))

(defn- absolutize [token context]
  (let [has-context (boolean (and context
                                  (every? #(or (identical? % placeholder-element)
                                               (let [p (and (html/tag? %) (html/parent %))]
                                                 (and p (html/tag? p))))
                                          context)))]
    (mapv (fn [t]
            (cond
              (and (seq t) (traversal? (first t)) (not= "descendant" (:type (first t))))
              (into [scope-token] t)

              (and has-context (not (some includes-scope-pseudo? t)))
              (into [scope-token {:type "descendant"}] t)

              :else t))
          token)))

(defn- reduce-rules [a b]
  (cond
    (or (identical? b false-func) (identical? a true-func)) a
    (or (identical? a false-func) (identical? b true-func)) b
    :else (fn [elem] (or (a elem) (b elem)))))

(defn- compile-rules [rules options context]
  (reduce (fn [previous rule]
            (if (identical? previous false-func)
              false-func
              (compile-general-selector previous rule options context)))
          true-func
          rules))

(defn compile-token
  "css-select's compileToken. Returns [query should-test-next-siblings]."
  [token options context]
  (let [token (->> token (filter seq) (mapv sort-by-procedure))
        context (or (:context options) context)
        array-context? (or (sequential? context) (some-> context class .isArray))
        final-context (when context (if (or (sequential? context) (some-> context class .isArray)) context [context]))
        token (absolutize token final-context)
        should-test-next-siblings (volatile! false)
        query (->> token
                   (map (fn [rules]
                          (let [rules (if (>= (count rules) 2)
                                        (let [[first* second*] rules]
                                          (cond
                                            (or (not= "pseudo" (:type first*)) (not= "scope" (:name first*))) rules
                                            (and array-context? (= "descendant" (:type second*)))
                                            (assoc rules 1 {:type "_flexibleDescendant"})
                                            (#{"adjacent" "sibling"} (:type second*))
                                            (do (vreset! should-test-next-siblings true) rules)
                                            :else rules))
                                        rules)]
                            (compile-rules rules options final-context))))
                   (reduce reduce-rules false-func))]
    [query @should-test-next-siblings]))

;; ---------------------------------------------------------------------------
;; cheerio-select

(def ^:private filter-names #{"first" "last" "eq" "gt" "nth" "lt" "even" "odd"})

(defn- positional-filter? [s]
  (and (= "pseudo" (:type s))
       (or (contains? filter-names (:name s))
           (and (= "not" (:name s)) (vector? (:data s))
                (some #(some positional-filter? %) (:data s))))))

(defn- group-selectors [selectors]
  [(filterv #(not (some positional-filter? %)) selectors)
   (filterv #(some positional-filter? %) selectors)])

(defn- remove-subsets [nodes]
  (let [nodes (ArrayList. ^java.util.Collection (vec nodes))]
    (loop [idx (dec (.size nodes))]
      (when (>= idx 0)
        (let [node (.get nodes idx)]
          (if (and (> idx 0) (>= (index-of-identical (subvec (vec nodes) 0 idx) node) 0))
            (.remove nodes (int idx))
            (loop [ancestor (html/parent node)]
              (when ancestor
                (if (>= (index-of-identical nodes ancestor) 0)
                  (.remove nodes (int idx))
                  (recur (html/parent ancestor)))))))
        (recur (dec idx))))
    (vec nodes)))

(defn- find* [root query should-test-next-siblings limit]
  (let [elems (if (sequential? root) (vec root) [root])
        elems (if should-test-next-siblings
                (into elems (mapcat next-siblings elems))
                elems)
        elems (if (or (sequential? root) should-test-next-siblings)
                (remove-subsets elems)
                (vec (html/children root)))]
    (into []
          (comp (filter #(and (html/tag? %) (query %)))
                (if (= limit ##Inf) identity (take limit)))
          (html/descendants-and-self elems))))

(defn- find-elements [root sel options limit]
  (if (= limit 0)
    []
    (let [[query should-test] (compile-token sel options root)]
      (find* root query should-test limit))))

(defn- filter-elements [elements sel options]
  (let [els (filterv html/tag? (if (sequential? elements) elements [elements]))]
    (if (empty? els)
      els
      (let [[query] (compile-token sel options nil)]
        (filterv query els)))))

(defn- js-parse-int [s]
  (when (string? s)
    (when-some [m (re-find #"^[+-]?\d+" (js-trim s))]
      (Long/parseLong (str/replace m "+" "")))))

(defn- get-limit [filter data]
  (let [num (when (some? data) (js-parse-int data))]
    (case filter
      "first" 1
      ("nth" "eq") (if num (if (>= num 0) (inc num) ##Inf) 0)
      "lt" (if num (if (>= num 0) num ##Inf) 0)
      "gt" (if num ##Inf 0)
      ##Inf)))

(declare filter-parsed)

(defn- filter-by-position [filter elems data options]
  (let [num (js-parse-int data)]
    (case filter
      ("first" "lt") elems
      "last" (if (seq elems) [(peek elems)] elems)
      ("nth" "eq") (if (and num (< (Math/abs (long num)) (count elems)))
                     [(if (neg? num) (nth elems (+ (count elems) num)) (nth elems num))]
                     [])
      "gt" (if num (vec (drop (inc num) elems)) [])
      "even" (vec (keep-indexed (fn [i e] (when (even? i) e)) elems))
      "odd" (vec (keep-indexed (fn [i e] (when (odd? i) e)) elems))
      "not" (let [filtered (set (filter-parsed data elems options))]
              (filterv #(not (contains? filtered %)) elems)))))

(def ^:private scope-pseudo {:type "pseudo" :name "scope" :data nil ::scope true})
(def ^:private custom-scope-pseudo {:type "pseudo" :name "scope" :data nil ::custom-scope true})

(defn- cheerio-includes-scope-pseudo? [t]
  (and (not (::scope t))
       (= "pseudo" (:type t))
       (or (= "scope" (:name t))
           (and (vector? (:data t))
                (some #(some cheerio-includes-scope-pseudo? %) (:data t))))))

(defn- add-context-if-scope [selector options scope-context]
  (if (and scope-context (some cheerio-includes-scope-pseudo? selector))
    (assoc options :context scope-context)
    options))

(defn- slice [v limit]
  (if (= limit ##Inf) (vec v) (vec (take limit v))))

(defn- find-filter-elements [root selector options query-for-selector? scope-context]
  (let [filter-index (index-of-identical selector (first (filter positional-filter? selector)))
        sub (subvec selector 0 filter-index)
        filter* (nth selector filter-index)
        limit (get-limit (:name filter*) (:data filter*))]
    (if (= limit 0)
      []
      (let [sub-opts (add-context-if-scope sub options scope-context)
            elems-no-limit (cond
                             (and (empty? sub) (not (sequential? root)))
                             (filterv html/tag? (html/children root))

                             (or (empty? sub) (and (= 1 (count sub)) (::scope (first sub))))
                             (filterv html/tag? (if (sequential? root) root [root]))

                             (or query-for-selector? (some traversal? sub))
                             (find-elements root [sub] sub-opts limit)

                             :else (filter-elements root [sub] sub-opts))
            elems (slice elems-no-limit limit)
            result (filter-by-position (:name filter*) elems (:data filter*) options)]
        (if (or (empty? result) (= (count selector) (inc filter-index)))
          result
          (let [remaining (subvec selector (inc filter-index))
                remaining-has-traversal (some traversal? remaining)
                remaining-opts (add-context-if-scope remaining options scope-context)
                remaining (if remaining-has-traversal
                            (let [r (if (#{"descendant" "adjacent"} (:type (first remaining)))
                                      (into [{:type "universal" :namespace nil}] remaining)
                                      remaining)]
                              (into [scope-pseudo] r))
                            remaining)]
            (cond
              (some positional-filter? remaining)
              (find-filter-elements result remaining options false scope-context)
              remaining-has-traversal
              (find-elements result [remaining] remaining-opts ##Inf)
              :else
              (filter-elements result [remaining] remaining-opts))))))))

(defn- document-root [node]
  (loop [n node]
    (if-some [p (html/parent n)] (recur p) n)))

(defn- filter-by-selector [selector elements options]
  (if (some traversal? selector)
    (let [root (or (:root options) (document-root (first elements)))
          sel (conj selector custom-scope-pseudo)]
      (find-filter-elements root sel options true elements))
    (find-filter-elements elements selector options false nil)))

(defn- filter-parsed [selector elements options]
  (if (empty? elements)
    []
    (let [[plain filtered-sels] (group-selectors selector)
          found (volatile! nil)
          early (when (seq plain)
                  (let [filtered (filter-elements elements plain options)]
                    (if (empty? filtered-sels)
                      [:return filtered]
                      (do (when (seq filtered) (vreset! found (set filtered)))
                          nil))))]
      (if early
        (second early)
        (let [result
              (loop [i 0]
                (if (and (< i (count filtered-sels))
                         (not= (count @found) (count elements)))
                  (let [missing (if @found
                                  (filterv #(and (html/tag? %) (not (contains? @found %))) elements)
                                  elements)]
                    (if (empty? missing)
                      nil
                      (let [filtered (filter-by-selector (nth filtered-sels i) elements options)]
                        (if (seq filtered)
                          (if (nil? @found)
                            (if (= i (dec (count filtered-sels)))
                              [:return filtered]
                              (do (vreset! found (set filtered)) (recur (inc i))))
                            (do (vswap! found into filtered) (recur (inc i))))
                          (recur (inc i))))))
                  nil))]
          (if result
            (second result)
            (if (some? @found)
              (if (= (count @found) (count elements))
                elements
                (filterv #(contains? @found %) elements))
              [])))))))

(defn- tree-path [node]
  (loop [n node path ()]
    (if-some [p (html/parent n)]
      (recur p (cons (index-of-identical (html/children p) n) path))
      (vec path))))

(defn- unique-sort [nodes]
  (let [nodes (vec (keep-indexed (fn [i n] (when (neg? (index-of-identical (subvec (vec nodes) (inc i)) n)) n))
                                 nodes))]
    (vec (sort-by tree-path
                  (fn [a b]
                    (or (first (remove zero? (map compare a b)))
                        (compare (count a) (count b))))
                  nodes))))

(defn select
  "cheerio-select's select(selector, root, options). root is a node or a vector of nodes.
   options: :context (a vector of nodes) and :root."
  [selector root options]
  (let [[plain filtered] (group-selectors (parse selector))
        results (cond-> (mapv #(find-filter-elements root % options true nil) filtered)
                  (seq plain) (conj (find-elements root plain options ##Inf)))]
    (case (count results)
      0 []
      1 (first results)
      (unique-sort (apply concat results)))))

(defn html-string?
  "cheerio's isHtml."
  [s]
  (boolean (re-find #"<[a-zA-Z][\s\S]*>" s)))

(defn find-in-document
  "$(selector) for a cheerio document loaded from doc: the matching elements."
  [doc ^String selector]
  (cond
    (empty? selector) []
    (html-string? selector) (html/parse-fragment selector)
    :else
    (let [context [doc]
          elems (if (re-find #"^[\t\n\x{B}\f\r \x{A0}\x{1680}\x{2000}-\x{200A}\x{2028}\x{2029}\x{202F}\x{205F}\x{3000}\x{FEFF}]*[~+]" selector)
                  context
                  (filterv html/tag? (html/children doc)))]
      (select selector elems {:context context :root doc}))))
