(ns com.yakread.lib.juice
  "A port of juice 8.1.0, which inlines CSS into HTML (for emails). It gives the same
   output as the JS library's synchronous juice(html, options), including its quirks: it
   uses ports of the same HTML parser (htmlparser2), selector engine (css-select) and CSS
   parser (mensch) that juice uses, in com.yakread.lib.juice.*.

   Options are juice's options as kebab-case keywords, e.g. :extra-css,
   :apply-style-tags, :remove-style-tags, :preserve-media-queries, :preserve-font-faces,
   :preserve-key-frames, :preserve-pseudos, :insert-preserved-extra-css,
   :apply-width-attributes, :apply-height-attributes, :apply-attributes-table-elements,
   :inline-pseudo-elements, :preserve-important, :style-attribute-name. Instead of juice's
   global settings, it also takes :code-blocks (like juice.codeBlocks, merged with the
   defaults) and :excluded-properties (like juice.excludedProperties).

   Fetching external resources (juiceResources, juiceFile) and xmlMode aren't supported.

   juice is Copyright (c) 2021 Automattic, under the MIT license."
  (:require
   [clojure.string :as str]
   [com.yakread.lib.juice.css :as css]
   [com.yakread.lib.juice.html :as html]
   [com.yakread.lib.juice.select :as select])
  (:import
   [java.util ArrayList LinkedHashMap]
   [java.util.regex Matcher Pattern]))

;; ---------------------------------------------------------------------------
;; JS compatibility

(def ^:private js-ws "[\\t\\n\\x{B}\\f\\r \\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}]")

(defn- type-error [msg] (ex-info msg {:type ::type-error}))

(defn- js-truthy? [x]
  (and (some? x) (not (false? x)) (not= x "")
       (not (and (number? x) (or (zero? x) (Double/isNaN (double x)))))))

(defn- js-parse-int
  "parseInt(s, 10), nil for NaN."
  [s]
  (when (string? s)
    (when-some [m (re-find #"^[+-]?\d+" (css/js-trim s))]
      (let [m (str/replace m "+" "")]
        (try (Long/parseLong m)
             (catch NumberFormatException _ (Double/parseDouble m)))))))

(defn- js-number->string [x]
  (cond
    (nil? x) "NaN"
    (and (double? x) (Double/isNaN x)) "NaN"
    (and (double? x) (== x (Math/rint x)) (< (Math/abs (double x)) 1e21)) (str (long x))
    :else (str x)))

(defn- js-upper [^String s] (.toUpperCase s java.util.Locale/ROOT))

(defn- replace-all [^String s ^Pattern p f]
  (let [m (.matcher p s)
        sb (StringBuffer.)]
    (while (.find m)
      (.appendReplacement m sb (Matcher/quoteReplacement (str (f m)))))
    (.appendTail m sb)
    (str sb)))

(defn- js-regex-source->pattern
  "Compiles the source of a JS regex. JS treats a { that doesn't start a quantifier as a
   literal, but Java doesn't, so this escapes those."
  ^String [^String source]
  (let [sb (StringBuilder.)
        n (count source)]
    (loop [i 0]
      (when (< i n)
        (let [c (.charAt source i)]
          (cond
            (= c \\) (do (.append sb c)
                         (when (< (inc i) n) (.append sb (.charAt source (inc i))))
                         (recur (+ i 2)))
            (= c \{) (do (if (re-find #"^\{\d+(,\d*)?\}" (subs source i))
                           (.append sb c)
                           (.append sb "\\{"))
                         (recur (inc i)))
            (= c \}) (do (if (re-find #"\{\d+(,\d*)?$" (str sb))
                           (.append sb c)
                           (.append sb "\\}"))
                         (recur (inc i)))
            :else (do (.append sb c) (recur (inc i)))))))
    (str sb)))

;; ---------------------------------------------------------------------------
;; utils, Selector and Property

(defn extract
  "juice.utils.extract: splits a selector list on commas, except inside [] and ()."
  [^String selector-text]
  (let [sels (ArrayList.)
        sel (StringBuilder.)]
    (loop [i 0 attr 0]
      (when (< i (count selector-text))
        (let [c (.charAt selector-text i)]
          (if (pos? attr)
            (do (.append sel c)
                (recur (inc i) (if (or (= c \]) (= c \))) (dec attr) attr)))
            (if (= c \,)
              (do (.add sels (str sel))
                  (.setLength sel 0)
                  (recur (inc i) attr))
              (let [attr (if (or (= c \[) (= c \()) (inc attr) attr)]
                (when (or (pos? (.length sel)) (not (#{\, \newline \space} c)))
                  (.append sel c))
                (recur (inc i) attr)))))))
    (when (pos? (.length sel))
      (.add sels (str sel)))
    (vec sels)))

(defn parse-css
  "juice.utils.parseCSS: [selector declarations] for each selector of each rule."
  [css]
  (let [rules (get-in (css/parse css) [:stylesheet :rules])]
    (vec (for [rule rules
               :when (= "rule" (:type rule))
               sel (:selectors rule)]
           [sel (:declarations rule)]))))

(defn- slick-first-expression
  "The parse() in juice's selector.js: the first slick expression, [] if slick can't parse
   it, or nil."
  [text]
  (try
    (let [expressions (css/slick-parse text)]
      (if (nil? expressions) nil (first expressions)))
    (catch Exception _
      [])))

(defn- compute-specificity [text parsed style-attribute]
  (let [expressions (if (some? parsed) parsed (slick-first-expression text))]
    (when (nil? expressions)
      (throw (type-error "Cannot read properties of undefined (reading 'length')")))
    (let [spec (reduce (fn [spec expression]
                         (let [pseudos (:pseudos expression)]
                           (cond-> spec
                             (:id expression) (update 1 inc)
                             (:attributes expression) (update 2 + (count (:attributes expression)))
                             (:class-list expression) (update 2 + (count (:class-list expression)))
                             (and (:tag expression) (not= "*" (:tag expression))) (update 3 inc)
                             pseudos (update 3 + (count pseudos))
                             pseudos (update 3 - (count (filter #(= "not" (:name %)) pseudos))))))
                       [(if style-attribute 1 0) 0 0 0]
                       expressions)
          nots (for [expression expressions
                     p (:pseudos expression)
                     :when (= "not" (:name p))]
                 (:value p))]
      (reduce (fn [spec not-text]
                (let [not-spec (compute-specificity not-text nil style-attribute)]
                  (mapv + spec not-spec)))
              spec
              (reverse nots)))))

(defn selector
  "new juice.Selector(text, styleAttribute)"
  ([text] (selector text false))
  ([text style-attribute]
   (let [parsed (delay (slick-first-expression text))]
     {:text text
      :style-attribute (boolean style-attribute)
      :parsed parsed
      :spec (delay (compute-specificity text @parsed style-attribute))})))

(defn- selector-specificity [sel] @(:spec sel))

(defn specificity
  "The specificity of a selector, as juice computes it."
  [text]
  (selector-specificity (selector text)))

(defn- compare-func [a b]
  (let [n (min (count a) (count b))]
    (or (some (fn [i]
                (let [x (nth a i) y (nth b i)]
                  (cond (== x y) nil (> x y) 1 :else -1)))
              (range n))
        (- (count a) (count b)))))

(defn compare-specificity
  "juice.utils.compare: the winning specificity vector (the second one on a draw)."
  [a b]
  (if (= 1 (compare-func a b)) a b))

(defn property
  "new juice.Property(prop, value, selector, priority, additionalPriority)"
  ([prop value sel] (property prop value sel 0 []))
  ([prop value sel priority additional-priority]
   {:prop prop :value value :selector sel :priority (or priority 0)
    :additional-priority (or additional-priority [])}))

(defn- property-vector [p]
  (let [v (into (vec (selector-specificity (:selector p))) (:additional-priority p))]
    (update v 0 + (:priority p))))

(defn- property-compare-func [a b]
  (compare-func (property-vector a) (property-vector b)))

(defn compare-properties
  "Property.prototype.compare: the property that wins (the second one on a draw)."
  [a b]
  (if (= 1 (property-compare-func a b)) a b))

(def ^:private ignored-pseudos ["hover" "active" "focus" "visited" "link"])

(defn- lex-css-checked
  "mensch.parse throws a TypeError when the CSS is undefined."
  [css]
  (when (nil? css)
    (throw (type-error "Cannot read properties of undefined (reading '-1')")))
  css)

(defn get-preserved-text
  "juice.utils.getPreservedText: the @media, @font-face, @keyframes and pseudo-class rules
   to keep in a <style> tag, or false."
  ([css options] (get-preserved-text css options nil))
  ([css {:keys [font-faces media-queries key-frames pseudos]} ignored]
   (let [rules (get-in (css/parse (lex-css-checked css)) [:stylesheet :rules])
         preserved (for [rule rules
                         :when (or (and font-faces (= "font-face" (:type rule)))
                                   (and media-queries (= "media" (:type rule)))
                                   (and key-frames (= "keyframes" (:type rule)))
                                   (and pseudos (:selectors rule)
                                        (some #(str/includes? (first (:selectors rule)) %) ignored)))]
                     (css/stringify {:stylesheet {:rules [rule]}} {:indentation "  "}))]
     (if (empty? preserved)
       false
       (str "\n" (str/join "\n" preserved) "\n")))))

;; ---------------------------------------------------------------------------
;; inlineDocument

(def ^:private width-elements #{"TABLE" "TD" "TH" "IMG"})
(def ^:private height-elements #{"TABLE" "TD" "TH" "IMG"})
(def ^:private table-elements #{"TABLE" "TH" "TR" "TD" "CAPTION" "COLGROUP" "COL" "THEAD" "TBODY" "TFOOT"})
(def ^:private non-visual-elements #{"HEAD" "TITLE" "BASE" "LINK" "STYLE" "META" "SCRIPT" "NOSCRIPT"})
(def ^:private style-to-attribute
  (array-map "background-color" "bgcolor"
             "background-image" "background"
             "text-align" "align"
             "vertical-align" "valign"))

(defn- prop-key
  "The key JS uses for obj[name]: undefined becomes \"undefined\"."
  [name]
  (if (nil? name) "undefined" name))

;; counterProps objects, which inherit from their parent's with Object.create.
(defn- counter-props [proto] {:own (LinkedHashMap.) :proto proto})

(defn- counter-get [cp k]
  (loop [cp cp]
    (when cp
      (if (.containsKey ^LinkedHashMap (:own cp) k)
        (.get ^LinkedHashMap (:own cp) k)
        (recur (:proto cp))))))

(defn- counter-has? [cp k]
  (loop [cp cp]
    (cond
      (nil? cp) false
      (.containsKey ^LinkedHashMap (:own cp) k) true
      :else (recur (:proto cp)))))

(defn- counter-put! [cp k v]
  (.put ^LinkedHashMap (:own cp) k v))

(defn- remove-important [value]
  (str/replace value (re-pattern (str js-ws "*!important\\z")) ""))

(defn- romanize [num]
  (if (or (nil? num) (and (double? num) (Double/isNaN num)))
    ::nan
    (let [digits (ArrayList. ^java.util.Collection (map str (js-number->string num)))
          key ["" "C" "CC" "CCC" "CD" "D" "DC" "DCC" "DCCC" "CM"
               "" "X" "XX" "XXX" "XL" "L" "LX" "LXX" "LXXX" "XC"
               "" "I" "II" "III" "IV" "V" "VI" "VII" "VIII" "IX"]
          roman (loop [i 2 roman ""]
                  (if (neg? i)
                    roman
                    (let [d (when (pos? (.size digits)) (.remove digits (int (dec (.size digits)))))
                          idx (when (and d (re-matches #"\d" d)) (+ (Long/parseLong d) (* i 10)))]
                      (recur (dec i) (str (if idx (get key idx "") "") roman)))))
          rest-str (apply str digits)
          rest-num (cond
                     (= "" rest-str) 0
                     (re-matches #"-?\d+" rest-str) (Long/parseLong rest-str)
                     :else nil)]
      (when (or (nil? rest-num) (neg? (inc rest-num)))
        (throw (ex-info "Invalid array length" {:type ::range-error})))
      (str (apply str (repeat rest-num "M")) roman))))

(defn- alphanumeric [num]
  (loop [num num s ""]
    (if (and (number? num) (> num 0))
      (let [t (mod (dec (long num)) 26)]
        (recur (quot (- (long num) t) 26) (str (char (+ 65 t)) s)))
      (not-empty s))))

(defn- apply-counter-style [counter style]
  (case style
    "lower-roman" (let [r (romanize counter)]
                    (if (= r ::nan)
                      (throw (type-error "numbers.romanize(...).toLowerCase is not a function"))
                      (str/lower-case r)))
    "upper-roman" (let [r (romanize counter)] (if (= r ::nan) "NaN" r))
    ("lower-latin" "lower-alpha") (if-some [a (alphanumeric counter)]
                                    (str/lower-case a)
                                    (throw (type-error "Cannot read properties of undefined (reading 'toLowerCase')")))
    ("upper-latin" "upper-alpha") (alphanumeric counter)
    (js-number->string counter)))

(defn- style-props ^LinkedHashMap [node]
  (.get (html/props node) "styleProps"))

(defn- find-variable-value [el variable]
  (loop [el el]
    (when el
      (let [sp (when (instance? com.yakread.lib.juice.html.Node el) (style-props el))]
        (when (nil? sp)
          (throw (type-error (str "Cannot use 'in' operator to search for '" variable "' in undefined"))))
        (if (.containsKey sp variable)
          (:value (.get sp variable))
          (recur (or (.get (html/props el) "pseudoElementParent") (html/parent el))))))))

(def ^:private strip-quotes-re #"^['\"]|['\"]\z")

(defn- parse-content [el]
  (let [content (:value (.get (style-props el) "content"))]
    (cond
      (or (= content "none") (= content "normal")) ""

      :else
      (if-some [m (re-find (Pattern/compile (str "^" js-ws "*url" js-ws "*\\(" js-ws "*([^\\n\\r\\x{2028}\\x{2029}]*?)" js-ws "*\\)" js-ws "*\\z")
                                            Pattern/CASE_INSENSITIVE)
                           content)]
        {:img (str/replace (second m) strip-quotes-re "")}
        (let [any "[^\\n\\r\\x{2028}\\x{2029}]"
              var-re (Pattern/compile (str "var" js-ws "*\\(" js-ws "*(" any "*?)" js-ws "*(," js-ws "*(" any "*?)" js-ws "*)?" js-ws "*\\)") Pattern/CASE_INSENSITIVE)
              counter-re (Pattern/compile (str "counter" js-ws "*\\(" js-ws "*(" any "*?)" js-ws "*(," js-ws "*(" any "*?)" js-ws "*)?" js-ws "*\\)") Pattern/CASE_INSENSITIVE)
              attr-re (Pattern/compile (str "attr" js-ws "*\\(" js-ws "*(" any "*?)" js-ws "*\\)") Pattern/CASE_INSENSITIVE)
              parsed (for [token (.split ^String content "['\"]" -1)
                           :when (not= token "")]
                       (let [var-match (re-find var-re token)
                             counter-match (re-find counter-re token)
                             attr-match (re-find attr-re token)
                             cp (.get (html/props el) "counterProps")]
                         (cond
                           var-match
                           (let [v (find-variable-value el (nth var-match 1))
                                 v (if (js-truthy? v) v (nth var-match 2))]
                             (when (nil? v)
                               (throw (type-error "Cannot read properties of undefined (reading 'replace')")))
                             (str/replace v strip-quotes-re ""))

                           (and counter-match (counter-has? cp (nth counter-match 1)))
                           (apply-counter-style (counter-get cp (nth counter-match 1)) (nth counter-match 3))

                           attr-match
                           (let [target (or (.get (html/props el) "pseudoElementParent") el)]
                             (some-> (html/attribs target) (.get (nth attr-match 1))))

                           :else token)))]
          (str/replace (apply str (map #(or % "") parsed)) "\\" ""))))))

(defn- pseudo-element-type [parsed-selector]
  (when (seq parsed-selector)
    (some (fn [p] (when (#{"before" "after"} (:name p)) (:name p)))
          (:pseudos (peek parsed-selector)))))

(defn- extract-background-url [^String value]
  (if (not (.startsWith value "url("))
    value
    (if-some [m (re-matches #"url\((?:\"([^\"']+)\"|'([^\"']+)'|([^\"']+))\)" value)]
      (or (nth m 1) (nth m 2) (nth m 3))
      value)))

(defn- inline-document [doc css options]
  (let [options (or options {})
        rules (parse-css css)
        edited-elements (ArrayList.)
        style-attribute-name (if (js-truthy? (:style-attribute-name options))
                               (:style-attribute-name options)
                               "style")
        counters (java.util.HashMap.)
        excluded (set (:excluded-properties options))
        get-props (fn [el] (html/props el))
        reset-counter! (fn [el value]
                         (let [cp (.get (get-props el) "counterProps")
                               tokens (vec (.split (Pattern/compile (str js-ws "+")) value -1))]
                           (loop [j 0]
                             (when (< j (count tokens))
                               (let [counter (nth tokens j)
                                     resetval (js-parse-int (get tokens (inc j)))]
                                 (when (nil? cp)
                                   (throw (type-error (str "Cannot set properties of undefined (setting '" counter "')"))))
                                 (if (nil? resetval)
                                   (do (.put counters counter 0)
                                       (counter-put! cp counter 0)
                                       (recur (inc j)))
                                   (do (.put counters counter resetval)
                                       (counter-put! cp counter resetval)
                                       (recur (+ j 2)))))))))
        increment-counter! (fn [el value]
                             (let [cp (.get (get-props el) "counterProps")
                                   tokens (vec (.split (Pattern/compile (str js-ws "+")) value -1))]
                               (loop [j 0]
                                 (when (< j (count tokens))
                                   (let [counter (nth tokens j)]
                                     (when (nil? cp)
                                       (throw (type-error (str "Cannot read properties of undefined (reading '" counter "')"))))
                                     (if (nil? (counter-get cp counter))
                                       (recur (inc j))
                                       (let [incrval (js-parse-int (get tokens (inc j)))
                                             add (fn [k by]
                                                   (let [old (.get counters k)
                                                         new (if (number? old) (+ old by) ##NaN)]
                                                     (.put counters k new)
                                                     new))]
                                         (if (nil? incrval)
                                           (do (counter-put! cp counter (add counter 1))
                                               (recur (inc j)))
                                           (do (counter-put! cp counter (add counter incrval))
                                               (recur (+ j 2)))))))))))
        add-props! (fn [el style sel]
                     (doseq [decl style
                             :when (= "property" (:type decl))]
                       (let [name (:name decl)
                             value (:value decl)
                             _ (when (= name "counter-reset") (reset-counter! el value))
                             _ (when (= name "counter-increment") (increment-counter! el value))
                             important (boolean (re-find #"!important\z" value))
                             value (if (and important (not (:preserve-important options)))
                                     (remove-important value)
                                     value)
                             start (get-in decl [:position :start])
                             _ (when (nil? start)
                                 (throw (type-error "Cannot read properties of undefined (reading 'line')")))
                             prop (property name value sel (if important 2 0) [(:line start) (:col start)])
                             sp (style-props el)
                             k (prop-key name)
                             existing (.get sp k)]
                         (when-not (contains? excluded name)
                           (when (or (nil? existing) (identical? prop (compare-properties existing prop)))
                             (let [prop (cond
                                          (and existing (not (identical? (:selector existing) sel)))
                                          (do (.remove sp k) prop)
                                          existing (assoc prop :next-prop existing)
                                          :else prop)]
                               (.put sp k prop)))))))
        handle-rule!
        (fn [[sel style]]
          (let [selector* (selector sel)
                parsed @(:parsed selector*)]
            (when (some? parsed)
              (let [pseudo-type (pseudo-element-type parsed)]
                (when-not (some (fn [part] (some #(contains? (set ignored-pseudos) (:name %)) (:pseudos part)))
                                parsed)
                  (let [sel (if pseudo-type
                              (css/expression->string
                               (update parsed (dec (count parsed))
                                       update :pseudos
                                       (fn [ps] (vec (remove #(#{"before" "after"} (:name %)) ps)))))
                              sel)
                        els (try (select/find-in-document doc sel)
                                 (catch Exception _ ::invalid))]
                    (when-not (= els ::invalid)
                      (doseq [el els]
                        (when-not (and (js-truthy? (html/node-name el))
                                       (contains? non-visual-elements (js-upper (html/node-name el))))
                          (let [el (if pseudo-type
                                     (let [k (str "pseudo" pseudo-type)
                                           props (get-props el)]
                                       (or (.get props k)
                                           (let [pseudo-el (first (html/parse-fragment "<span />"))
                                                 pprops (get-props pseudo-el)]
                                             (.put pprops "pseudoElementType" pseudo-type)
                                             (.put pprops "pseudoElementParent" el)
                                             (.put pprops "counterProps" (.get props "counterProps"))
                                             (.put props k pseudo-el)
                                             pseudo-el)))
                                     el)
                                props (get-props el)]
                            (when (nil? (.get props "styleProps"))
                              (.put props "styleProps" (html/js-object))
                              (let [style-attr (html/get-attr el style-attribute-name)]
                                (when (js-truthy? style-attr)
                                  (let [parsed-css (parse-css (str "* { " style-attr " } "))]
                                    (when (empty? parsed-css)
                                      (throw (type-error "Cannot read properties of undefined (reading '1')")))
                                    (add-props! el (second (first parsed-css)) (selector "<style>" true)))))
                              (.add edited-elements el))
                            (when (nil? (.get props "counterProps"))
                              (let [p (html/parent el)
                                    parent-cp (when p (.get (get-props p) "counterProps"))]
                                (.put props "counterProps" (counter-props parent-cp))))
                            (add-props! el style selector*)))))))))))
        set-style-attrs! (fn [el]
                           (let [sp (style-props el)
                                 props (ArrayList.)]
                             (doseq [k (html/js-keys sp)]
                               (loop [np (.get sp k)]
                                 (when np
                                   (.add props np)
                                   (recur (:next-prop np)))))
                             (java.util.Collections/sort props (comparator #(neg? (property-compare-func %1 %2))))
                             (let [s (->> props
                                          (remove #(= "content" (:prop %)))
                                          (map #(str (prop-key (:prop %)) ": " (str/replace (:value %) "\"" "'") ";"))
                                          (str/join " "))]
                               (when (not= s "")
                                 (html/set-attr! el style-attribute-name s)))))
        inline-pseudo-elements! (fn [el]
                                  (let [props (get-props el)]
                                    (when (and (.get props "pseudoElementType")
                                               (.get (style-props el) "content"))
                                      (let [parsed (parse-content el)]
                                        (if (and (map? parsed) (:img parsed))
                                          (do (html/set-name! el "img")
                                              (html/set-attr! el "src" (:img parsed)))
                                          (html/set-text! el parsed))
                                        (let [parent (.get props "pseudoElementParent")]
                                          (if (= "before" (.get props "pseudoElementType"))
                                            (html/prepend! parent [el])
                                            (html/append! parent [el])))))))
        set-dimension-attrs! (fn [el dimension elements]
                               (when (js-truthy? (html/node-name el))
                                 (let [el-name (js-upper (html/node-name el))]
                                   (when (contains? elements el-name)
                                     (let [sp (style-props el)]
                                       (loop [ks (html/js-keys sp)]
                                         (when-some [k (first ks)]
                                           (let [p (.get sp k)]
                                             (if (= dimension (:prop p))
                                               (let [value (cond-> (:value p)
                                                             (:preserve-important options) remove-important)]
                                                 (cond
                                                   (str/includes? value "px")
                                                   (html/set-attr! el dimension (str/replace-first value "px" ""))
                                                   (and (contains? table-elements el-name) (str/includes? value "%"))
                                                   (html/set-attr! el dimension value)
                                                   :else (recur (rest ks))))
                                               (recur (rest ks)))))))))))
        set-attributes-on-table-elements! (fn [el]
                                            (when (js-truthy? (html/node-name el))
                                              (let [el-name (js-upper (html/node-name el))]
                                                (when (contains? table-elements el-name)
                                                  (let [sp (style-props el)]
                                                    (doseq [k (html/js-keys sp)
                                                            :let [p (.get sp k)]
                                                            :when (contains? style-to-attribute (:prop p))]
                                                      (let [attr (style-to-attribute (:prop p))
                                                            value (cond-> (:value p)
                                                                    (:preserve-important options) remove-important)
                                                            value (if (= attr "background")
                                                                    (extract-background-url value)
                                                                    value)]
                                                        (when-not (re-find #"(?i)(linear|radial)-gradient\(" value)
                                                          (html/set-attr! el attr value)))))))))]
    (run! handle-rule! rules)
    (run! set-style-attrs! (vec edited-elements))
    (when (:inline-pseudo-elements options)
      (run! inline-pseudo-elements! (vec edited-elements)))
    (when (:apply-width-attributes options)
      (run! #(set-dimension-attrs! % "width" width-elements) (vec edited-elements)))
    (when (:apply-height-attributes options)
      (run! #(set-dimension-attrs! % "height" height-elements) (vec edited-elements)))
    (when (:apply-attributes-table-elements options)
      (run! set-attributes-on-table-elements! (vec edited-elements)))
    (when (and (js-truthy? (:insert-preserved-extra-css options))
               (js-truthy? (:extra-css options)))
      (let [preserved-text (get-preserved-text (:extra-css options)
                                               {:media-queries (:preserve-media-queries options)
                                                :font-faces (:preserve-font-faces options)
                                                :key-frames (:preserve-key-frames options)})]
        (when (js-truthy? preserved-text)
          (let [insert (:insert-preserved-extra-css options)
                append-to (if (not (true? insert))
                            (if (string? insert) (select/find-in-document doc insert) [])
                            (let [head (select/find-in-document doc "head")]
                              (if (seq head)
                                head
                                (let [body (select/find-in-document doc "body")]
                                  (if (seq body) body [doc])))))]
            (when-some [target (first append-to)]
              (html/append! target (html/parse-fragment (str "<style>" preserved-text "</style>"))))))))
    doc))

;; ---------------------------------------------------------------------------
;; juiceDocument

(def ^:private default-options
  {:extra-css ""
   :insert-preserved-extra-css true
   :apply-style-tags true
   :remove-style-tags true
   :preserve-media-queries true
   :preserve-font-faces true
   :preserve-key-frames true
   :preserve-pseudos true
   :apply-width-attributes true
   :apply-height-attributes true
   :apply-attributes-table-elements true
   :url ""})

(defn- get-styles-data [doc options]
  (let [results (ArrayList.)]
    (doseq [style-element (select/find-in-document doc "style")]
      (let [kids (html/children style-element)]
        (if (not= 1 (.size kids))
          (when (:remove-style-tags options)
            (html/remove! style-element))
          (let [child (.get kids 0)
                style-data (html/data child)
                embed? (some? (html/get-attr style-element "data-embed"))]
            (when (and (:apply-style-tags options) (not embed?))
              (.add results style-data))
            (when (and (:remove-style-tags options) (not embed?))
              (let [preserved-text (get-preserved-text style-data
                                                       {:media-queries (:preserve-media-queries options)
                                                        :font-faces (:preserve-font-faces options)
                                                        :key-frames (:preserve-key-frames options)
                                                        :pseudos (:preserve-pseudos options)}
                                                       ignored-pseudos)]
                (if (js-truthy? preserved-text)
                  (html/set-data! child preserved-text)
                  (html/remove! style-element))))
            (html/remove-attr! style-element "data-embed")))))
    (vec results)))

(defn- juice-document [doc options]
  (let [options (merge default-options options)
        css (str/join "\n" (map #(or % "") (get-styles-data doc options)))
        extra-css (:extra-css options)
        css (str css "\n" (if (nil? extra-css) "undefined" extra-css))]
    (inline-document doc css options)))

;; ---------------------------------------------------------------------------
;; Code blocks and the entry points

(def default-code-blocks
  "juice.codeBlocks: template code that's left alone."
  (array-map :EJS {:start "<%" :end "%>"}
             :HBS {:start "{{" :end "}}"}))

(defn- encode-code-blocks [html code-blocks lookup]
  (reduce (fn [html {:keys [start end]}]
            (replace-all html
                         (Pattern/compile (js-regex-source->pattern (str start "([\\S\\s]*?)" end)))
                         (fn [^Matcher m]
                           (.add ^ArrayList lookup (.group m))
                           (str "JUICE_CODE_BLOCK_" (dec (.size ^ArrayList lookup)) "_"))))
          html
          (vals code-blocks)))

(defn- decode-code-blocks [html ^ArrayList lookup]
  (reduce (fn [html index]
            (replace-all html
                         (Pattern/compile (str "JUICE_CODE_BLOCK_" index "_(=\"\")?") Pattern/CASE_INSENSITIVE)
                         (fn [_] (.get lookup index))))
          html
          (range (.size lookup))))

(defn- call-with-big-stack
  "Calls f on a thread with a 64 MB stack and returns its result. The HTML code recurses
   once per level of nesting, like the JS libraries do, and a default JVM thread stack
   overflows on HTML that V8 handles."
  [f]
  (let [result (promise)
        thread (Thread. nil
                        (fn []
                          (deliver result (try
                                            {:value (f)}
                                            (catch Throwable t
                                              {:error t}))))
                        "juice"
                        (* 64 1024 1024))]
    (.start thread)
    (let [{:keys [value error]} @result]
      (when error (throw error))
      value)))

(defn- run-cheerio [html options f]
  (when (:xml-mode options)
    (throw (ex-info "xmlMode isn't supported" {})))
  (call-with-big-stack
   (fn []
     (let [lookup (ArrayList.)
           code-blocks (merge default-code-blocks (:code-blocks options))
           doc (html/parse (encode-code-blocks html code-blocks lookup))]
       (f doc)
       (decode-code-blocks (html/render doc) lookup)))))

(defn juice
  "Like juice(html, options) in JS: inlines the CSS from the document's <style> tags (and
   :extra-css) into style attributes. Returns the new HTML."
  ([html] (juice html {}))
  ([html options]
   (run-cheerio html options #(juice-document % options))))

(defn inline-content
  "Like juice.inlineContent(html, css, options) in JS: inlines css into html. Unlike
   juice, this doesn't apply juice's default options."
  ([html css] (inline-content html css {}))
  ([html css options]
   (run-cheerio html options #(inline-document % css options))))
