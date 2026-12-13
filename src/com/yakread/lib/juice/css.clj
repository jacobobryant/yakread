(ns com.yakread.lib.juice.css
  "The CSS parsing juice 8.1.0 uses: a port of mensch 0.3.4 (a lenient CSS parser and
   stringifier) and of slick 1.12.2's selector parser (for specificity).

   mensch is Copyright (c) Brett Stimmerman, and slick is Copyright (c) Valerio Proietti,
   both under the MIT license."
  (:require
   [clojure.string :as str])
  (:import
   [java.util.regex Matcher Pattern]))

(def ^:private js-ws-chars
  "\\t\\n\\x{B}\\f\\r \\x{A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}")

(def ^:private js-trim-re (Pattern/compile (str "^[" js-ws-chars "]+|[" js-ws-chars "]+\\z")))

(defn js-trim
  "String.prototype.trim"
  ^String [^String s]
  (.replaceAll (.matcher ^Pattern js-trim-re s) ""))

;; ---------------------------------------------------------------------------
;; mensch: lexer

(def ^:private at-rules
  [{:name "media"}
   {:name "keyframes"}
   {:name "-webkit-keyframes" :type "keyframes" :prefix "-webkit-"}
   {:name "-moz-keyframes" :type "keyframes" :prefix "-moz-"}
   {:name "-ms-keyframes" :type "keyframes" :prefix "-ms-"}
   {:name "-o-keyframes" :type "keyframes" :prefix "-o-"}
   {:name "font-face"}
   {:name "import" :state "before-at-value"}
   {:name "charset" :state "before-at-value"}
   {:name "supports"}
   {:name "viewport"}
   {:name "namespace" :state "before-at-value"}
   {:name "document"}
   {:name "-moz-document" :type "document" :prefix "-moz-"}
   {:name "page"}])

(defn lex
  "mensch's lexer: a vector of tokens."
  [^String css]
  (let [n (count css)
        buffer (StringBuilder.)
        column (volatile! 0)
        cursor (volatile! -1)
        depth (volatile! 0)
        line (volatile! 1)
        stack (java.util.ArrayList. ["before-selector"])
        token (volatile! {})
        tokens (java.util.ArrayList.)
        state #(when (pos? (.size stack)) (.get stack (dec (.size stack))))
        get-state (fn [index]
                    (let [i (- (.size stack) 1 index)]
                      (when (and (>= i 0) (< i (.size stack))) (.get stack i))))
        char-at (fn [i] (when (and (>= i 0) (< i n)) (.charAt css (int i))))
        next-string? (fn [^String s]
                       (let [start (inc @cursor)]
                         (and (<= (+ start (count s)) n)
                              (.startsWith css s (int start)))))
        find* (fn [^String s]
                (let [pos (.indexOf (subs css (max 0 @cursor)) s)]
                  (when (pos? pos) pos)))
        peek* (fn [offset] (char-at (+ @cursor offset)))
        pop-state! (fn [] (when (pos? (.size stack)) (.remove stack (int (dec (.size stack))))))
        push-state! (fn [s] (.add stack s))
        replace-state! (fn [s]
                         (if (pos? (.size stack))
                           (.set stack (int (dec (.size stack))) s)
                           ;; stack[-1] = state in JS: no effect on the stack.
                           nil))
        skip! (fn
                ([] (if (= \newline (char-at @cursor))
                      (do (vswap! line inc) (vreset! column 1))
                      (vswap! column inc))
                 (vswap! cursor inc))
                ([k] (if (= k 1)
                       (do (if (= \newline (char-at @cursor))
                             (do (vswap! line inc) (vreset! column 1))
                             (vswap! column inc))
                           (vswap! cursor inc))
                       (let [skip-str (subs css (max 0 (min n @cursor)) (max 0 (min n (+ @cursor k))))
                             parts (.split skip-str "\n" -1)]
                         (when (> (alength parts) 1)
                           (vswap! line + (dec (alength parts)))
                           (vreset! column 1))
                         (vswap! column + (count (aget parts (dec (alength parts)))))
                         (vswap! cursor + k)))))
        add-token! (fn []
                     (vswap! token assoc :end {:line @line :col @column})
                     (.add tokens @token)
                     (.setLength buffer 0)
                     (vreset! token {}))
        initialize-token! (fn [type]
                            (vreset! token {:type type :start {:line @line :col @column}}))
        buf #(str buffer)
        append! (fn [c] (.append buffer (char c)))]
    (loop []
      (skip!)
      (when-some [ch (char-at @cursor)]
        (case ch
          \space
          (when (#{"selector" "value" "value-paren" "at-group" "at-value" "comment"
                   "double-string" "single-string"} (state))
            (append! ch))

          (\newline \tab \return \formfeed)
          (case (state)
            ("value" "value-paren" "at-group" "comment" "single-string" "double-string" "selector")
            (append! ch)
            "at-value"
            (when (= ch \newline)
              (vswap! token assoc :value (js-trim (buf)))
              (add-token!)
              (pop-state!))
            nil)

          \:
          (case (state)
            "name" (do (vswap! token assoc :name (js-trim (buf)))
                       (.setLength buffer 0)
                       (replace-state! "before-value"))
            "before-selector" (do (append! ch)
                                  (initialize-token! "selector")
                                  (push-state! "selector"))
            "before-value" (do (replace-state! "value")
                               (append! ch))
            (append! ch))

          \;
          (case (state)
            ("name" "before-value" "value")
            (do (when (pos? (count (js-trim (buf))))
                  (vswap! token assoc :value (js-trim (buf)))
                  (add-token!))
                (replace-state! "before-name"))
            "value-paren" (append! ch)
            "at-value" (do (vswap! token assoc :value (js-trim (buf)))
                           (add-token!)
                           (pop-state!))
            "before-name" nil
            (append! ch))

          \{
          (case (state)
            "selector"
            (if (= \\ (peek* -1))
              (append! ch)
              (do (vswap! token assoc :text (js-trim (buf)))
                  (add-token!)
                  (replace-state! "before-name")
                  (vswap! depth inc)))

            "at-group"
            (do (vswap! token assoc :name (js-trim (buf)))
                (case (:type @token)
                  ("font-face" "viewport" "page") (push-state! "before-name")
                  (push-state! "before-selector"))
                (add-token!)
                (vswap! depth inc))

            ("name" "at-rule")
            (do (vswap! token assoc :name (js-trim (buf)))
                (add-token!)
                (push-state! "before-name")
                (vswap! depth inc))

            ("comment" "double-string" "single-string") (append! ch)

            "before-value" (do (replace-state! "value")
                               (append! ch))
            nil)

          \}
          (case (state)
            ("before-name" "name" "before-value" "value")
            (do (when (pos? (.length buffer))
                  (vswap! token assoc :value (js-trim (buf))))
                (when (and (not-empty (:name @token)) (not-empty (:value @token)))
                  (add-token!))
                (initialize-token! "end")
                (add-token!)
                (pop-state!)
                (when (= "at-group" (state))
                  (initialize-token! "at-group-end")
                  (add-token!)
                  (pop-state!))
                (when (pos? @depth) (vswap! depth dec)))

            ("at-group" "before-selector" "selector")
            (if (= \\ (peek* -1))
              (append! ch)
              (do (when (and (pos? @depth) (= "at-group" (get-state 1)))
                    (initialize-token! "at-group-end")
                    (add-token!))
                  (when (> @depth 1) (pop-state!))
                  (when (pos? @depth) (vswap! depth dec))))

            ("double-string" "single-string" "comment") (append! ch)
            nil)

          (\" \')
          (do (case (state)
                "double-string" (when (and (= ch \") (not= \\ (peek* -1)))
                                  (pop-state!))
                "single-string" (when (and (= ch \') (not= \\ (peek* -1)))
                                  (pop-state!))
                "before-at-value" (do (replace-state! "at-value")
                                      (push-state! (if (= ch \") "double-string" "single-string")))
                "before-value" (do (replace-state! "value")
                                   (push-state! (if (= ch \") "double-string" "single-string")))
                "comment" nil
                (when (not= \\ (peek* -1))
                  (push-state! (if (= ch \") "double-string" "single-string"))))
              (append! ch))

          \/
          (case (state)
            ("comment" "double-string" "single-string") (append! ch)
            ("before-value" "selector" "name" "value")
            (if (= \* (peek* 1))
              (when-some [pos (find* "*/")]
                (skip! (inc pos)))
              (do (when (= "before-value" (state)) (replace-state! "value"))
                  (append! ch)))
            (if (= \* (peek* 1))
              (do (initialize-token! "comment")
                  (push-state! "comment")
                  (skip!))
              (append! ch)))

          \*
          (case (state)
            "comment" (if (= \/ (peek* 1))
                        (do (vswap! token assoc :text (buf))
                            (skip!)
                            (add-token!)
                            (pop-state!))
                        (append! ch))
            "before-selector" (do (append! ch)
                                  (initialize-token! "selector")
                                  (push-state! "selector"))
            "before-value" (do (replace-state! "value")
                               (append! ch))
            (append! ch))

          \@
          (case (state)
            ("comment" "double-string" "single-string") (append! ch)
            "before-value" (do (replace-state! "value")
                               (append! ch))
            (if-some [rule (some #(when (next-string? (:name %)) %) at-rules)]
              (do (initialize-token! (:name rule))
                  (push-state! (or (:state rule) "at-group"))
                  (skip! (count (:name rule)))
                  (when (:prefix rule) (vswap! token assoc :prefix (:prefix rule)))
                  (when (:type rule) (vswap! token assoc :type (:type rule))))
              (append! ch)))

          \(
          (do (case (state)
                "value" (push-state! "value-paren")
                "before-value" (replace-state! "value")
                nil)
              (append! ch))

          \)
          (do (case (state)
                "value-paren" (pop-state!)
                "before-value" (replace-state! "value")
                nil)
              (append! ch))

          (do (case (state)
                "before-selector" (do (initialize-token! "selector")
                                      (push-state! "selector"))
                "before-name" (do (initialize-token! "property")
                                  (replace-state! "name"))
                "before-value" (replace-state! "value")
                "before-at-value" (replace-state! "at-value")
                nil)
              (append! ch)))
        (recur)))
    (vec tokens)))

;; ---------------------------------------------------------------------------
;; mensch: parser

(defn- truthy? [x] (and (some? x) (not (false? x)) (not= x "") (not (and (number? x) (zero? x)))))

(defn- ast-node [token override]
  (let [node (reduce (fn [node k]
                       (if (truthy? (get token k))
                         (assoc node k (if (truthy? (get override k)) (get override k) (get token k)))
                         node))
                     {}
                     [:type :name :value])
        node (reduce (fn [node [k v]]
                       (if (truthy? (get node k)) node (assoc node k v)))
                     node
                     override)]
    (assoc node :position {:start (:start token) :end (:end token)})))

(defn parse
  "mensch's parse(css, {position: true, comments: true}): {:stylesheet {:rules [...]}}.
   Nodes are maps with keyword keys, like the JS objects."
  [css]
  (let [tokens (java.util.ArrayDeque. ^java.util.Collection (lex css))
        depth (volatile! 0)
        next! #(.pollFirst tokens)]
    (letfn [(parse-tokens-while [condition]
              (loop [nodes []]
                (let [token (next!)]
                  (if (and token (condition token))
                    (let [node (parse-token token)]
                      (recur (cond-> nodes node (conj node))))
                    (do (when (and token (not= "end" (:type token)))
                          (.addFirst tokens token))
                        nodes)))))
            (parse-declarations []
              (parse-tokens-while #(contains? #{"property" "comment"} (:type %))))
            (parse-rules []
              (parse-tokens-while (fn [_] (not (zero? @depth)))))
            (parse-at-group [token]
              (vswap! depth inc)
              (ast-node token
                        (case (:type token)
                          ("font-face" "viewport") {:declarations (parse-declarations)}
                          "page" {:prefix (:prefix token) :declarations (parse-declarations)}
                          {:prefix (:prefix token) :rules (parse-rules)})))
            (parse-token [token]
              (case (:type token)
                "property" (ast-node token {})
                "selector" (ast-node token {:type "rule"
                                            :selectors (mapv js-trim (.split ^String (:text token) "," -1))
                                            :declarations (parse-declarations)})
                "at-group-end" (do (vswap! depth dec) nil)
                ("media" "keyframes") (parse-at-group token)
                "comment" (ast-node token {:text (:text token)})
                ("charset" "import" "namespace") (ast-node token {})
                ("font-face" "supports" "viewport" "document" "page") (parse-at-group token)
                nil))]
      {:type "stylesheet"
       :stylesheet {:rules (loop [rules []]
                             (if-some [token (next!)]
                               (let [rule (parse-token token)]
                                 (recur (cond-> rules rule (conj rule))))
                               rules))}})))

;; ---------------------------------------------------------------------------
;; mensch: stringify

(defn stringify
  "mensch's stringify(ast, {comments: false, indentation}) (not compressed)."
  [ast {:keys [indentation]}]
  (let [level (volatile! 1)
        n "\n"
        s " "
        indent (fn [] (apply str (repeat (dec @level) (or indentation ""))))]
    (letfn [(reduce* [items f]
              (reduce (fn [results item]
                        (let [result (if (= "comment" (:type item)) "" (f item))]
                          (if (not-empty result) (conj results result) results)))
                      []
                      items))
            (stringify-at-rule [node]
              (str "@" (:type node) " " (if (contains? node :value) (:value node) "undefined") ";" n))
            (stringify-at-group [node]
              (let [label (if (truthy? (:name node)) (str " " (:name node)) "")
                    chomp (not= "page" (:type node))]
                (str "@" (or (:prefix node) "") (:type node) label s (stringify-block node chomp) n)))
            (stringify-rule [node]
              (let [label (if (:selectors node)
                            (str/join (str "," n) (:selectors node))
                            (str "@" (:type node) (if (truthy? (:name node)) (str " " (:name node)) "")))]
                (str (indent) label s (stringify-block node false) n)))
            (stringify-block [node chomp]
              (let [[children f] (if (:rules node)
                                   [(:rules node) stringify-rule]
                                   [(:declarations node) stringify-declaration])
                    children (stringify-children children f)
                    children (if (not-empty children)
                               (str n children (if chomp "" n))
                               children)]
                (str "{" children (indent) "}")))
            (stringify-children [children f]
              (if (nil? children)
                ""
                (do (vswap! level inc)
                    (let [results (reduce* children f)]
                      (vswap! level dec)
                      (if (empty? results) "" (str/join n results))))))
            (stringify-declaration [node]
              (when (= "property" (:type node))
                (let [name (if (truthy? (:name node)) (str (:name node) ":" s) "")]
                  (str (indent) name (:value node) ";"))))
            (stringify-node [node]
              (case (:type node)
                "rule" (stringify-rule node)
                ("media" "keyframes") (stringify-at-group node)
                "comment" ""
                ("import" "charset" "namespace") (stringify-at-rule node)
                ("font-face" "supports" "viewport" "document" "page") (stringify-at-group node)
                nil))]
      (js-trim (str/join "\n" (reduce* (get-in ast [:stylesheet :rules]) stringify-node))))))

;; ---------------------------------------------------------------------------
;; slick's parser

(def ^:private slick-re
  (let [S (str "[" js-ws-chars "]")
        U (str "(?:[\\w\\x{a1}-\\x{FFFF}\\x{10000}-\\x{10FFFF}-]|\\\\[^" js-ws-chars "0-9a-f])")
        U1 (str "(?:[:\\w\\x{a1}-\\x{FFFF}\\x{10000}-\\x{10FFFF}-]|\\\\[^" js-ws-chars "0-9a-f])")
        comb "[>+~`!@$%\\^&={}\\\\;</]"
        dot "[^\\n\\r\\x{2028}\\x{2029}]"]
    (Pattern/compile
     (str "^(?:" S "*(,)" S "*"
          "|" S "*(" comb "+)" S "*"
          "|(" S "+)"
          "|(" U "+|\\*)"
          "|\\#(" U "+)"
          "|\\.(" U "+)"
          "|\\[" S "*(" U1 "+)(?:" S "*([*^$!~|]?=)(?:" S "*(?:([\"']?)(" dot "*?)\\9)))?" S "*\\](?!\\])"
          "|(:+)(" U "+)(?:\\((?:(?:([\"'])([^\\x{B}]*)\\13)|((?:\\([^)]+\\)|[^()]*)+))\\))?)"))))

(def ^:private object-prototype-keys
  "Keys that a plain JS object (like slick's cache) has without anyone setting them."
  #{"constructor" "__defineGetter__" "__defineSetter__" "hasOwnProperty" "__lookupGetter__"
    "__lookupSetter__" "isPrototypeOf" "propertyIsEnumerable" "toString" "valueOf"
    "__proto__" "toLocaleString"})

(defn- unescape-slick [s] (str/replace (str s) "\\" ""))

(defn- truthy-str [s] (when (not-empty s) s))

(defn- slick-replace
  "One step of new Expressions(expression): consumes one match. Returns [expressions rest]."
  [expressions m]
  (let [g #(truthy-str (.group ^Matcher m (int %)))
        separator (g 1)
        combinator (g 2)
        combinator-children (g 3)
        tag-name (g 4)
        id (g 5)
        class-name (g 6)
        attribute-key (g 7)
        attribute-operator (.group ^Matcher m 8)
        attribute-value (g 10)
        pseudo-marker (g 11)
        pseudo-class (g 12)
        pseudo-quoted-value (g 14)
        pseudo-value (g 15)
        new-expression? (or separator (empty? expressions))
        expressions (if new-expression? (conj expressions []) expressions)]
    (if separator
      expressions
      (let [expression (peek expressions)
            new-part? (or combinator combinator-children (empty? expression))
            expression (if new-part?
                         (conj expression {:combinator (or combinator " ") :tag "*"})
                         expression)
            current (peek expression)
            current (cond
                      tag-name (assoc current :tag (unescape-slick tag-name))
                      id (assoc current :id (unescape-slick id))
                      class-name
                      (let [unescaped (unescape-slick class-name)
                            current (update current :classes #(or % #{}))]
                        (if (or (contains? (:classes current) unescaped)
                                (contains? object-prototype-keys unescaped))
                          current
                          (-> current
                              (update :classes conj unescaped)
                              (update :class-list #(vec (sort (conj (or % []) unescaped)))))))
                      pseudo-class
                      (let [v (or pseudo-value pseudo-quoted-value)]
                        (update current :pseudos (fnil conj [])
                                {:type (if (= 1 (count pseudo-marker)) "class" "element")
                                 :name (unescape-slick pseudo-class)
                                 :value (when v (unescape-slick v))}))
                      attribute-key
                      (update current :attributes (fnil conj [])
                              {:operator attribute-operator
                               :name (unescape-slick attribute-key)
                               :value (when attribute-value (unescape-slick attribute-value))})
                      :else current)]
        (conj (pop expressions) (conj (pop expression) current))))))

(defn slick-parse
  "slick's parse: a vector of expressions, each a vector of parts. Returns nil where JS
   would get something other than an Expressions object from slick's cache, and throws
   for invalid expressions."
  [expression]
  (when (some? expression)
    (let [expression (str/replace (str expression)
                                  (re-pattern (str "^[" js-ws-chars "]+|[" js-ws-chars "]+\\z"))
                                  "")]
      (if (contains? object-prototype-keys expression)
        nil
        (loop [expressions []
               remaining expression]
          (if (empty? remaining)
            expressions
            (let [m (.matcher ^Pattern slick-re remaining)]
              (if (.find m)
                (recur (slick-replace expressions m) (subs remaining (.end m)))
                (throw (ex-info (str expression " is an invalid expression") {}))))))))))

(defn part->string [{:keys [tag id classes class-list attributes pseudos]}]
  (when (and classes (nil? class-list))
    (throw (ex-info "Cannot read properties of undefined (reading 'join')" {})))
  (str (or tag "*")
       (when id (str "#" id))
       (when classes (str "." (str/join "." class-list)))
       (apply str (for [{:keys [name operator value]} attributes]
                    (str "[" name (when operator (str operator "\"" (if (nil? value) "null" value) "\"")) "]")))
       (apply str (for [{:keys [name value]} pseudos]
                    (str ":" name (when (not-empty value) (str "(" value ")")))))))

(defn expression->string [expression]
  (str/join " " (for [part expression]
                  (str (when (not= " " (:combinator part)) (str (:combinator part) " "))
                       (part->string part)))))
