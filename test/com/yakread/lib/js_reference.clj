(ns com.yakread.lib.js-reference
  "Runs the JS libraries that com.yakread.lib.readability and com.yakread.lib.juice replace,
   so tests can compare outputs. Needs Node and `npm ci` in test/js-reference."
  (:require
   [cheshire.core :as cheshire]
   [clojure.java.io :as io])
  (:import
   [java.io BufferedReader BufferedWriter]))

(def ^:private dir "test/js-reference")

(defn available? []
  (.exists (io/file dir "node_modules")))

(def ^:private process
  (delay
    (when-not (available?)
      (throw (ex-info (str "The JS reference libraries aren't installed. Run `npm ci` in " dir ".")
                      {})))
    (let [p (.start (doto (ProcessBuilder. ["node" "reference.js"])
                      (.directory (io/file dir))
                      (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT)))]
      {:process p
       :in (BufferedWriter. (io/writer (.getOutputStream p) :encoding "UTF-8"))
       :out (BufferedReader. (io/reader (.getInputStream p) :encoding "UTF-8"))})))

(defn call
  "Calls fn-name (\"readability\" or \"juice\") in Node with input, and returns the result
   with string keys. Throws if the JS code threw."
  [fn-name input]
  (let [{:keys [^BufferedWriter in ^BufferedReader out]} @process]
    (locking process
      (.write in (cheshire/generate-string {:fn fn-name :input input}))
      (.newLine in)
      (.flush in)
      (let [{:strs [result exception]} (cheshire/parse-string (.readLine out))]
        (when exception
          (throw (ex-info (str "JS exception: " exception) {:fn-name fn-name})))
        result))))

(defn readability
  "Runs @mozilla/readability 0.4.4 on html, with jsdom 21. opts are Readability options."
  [html url & [opts]]
  (call "readability" {:html html :url url :options (or opts {})}))

(defn juice
  "Runs juice 8.1.0's synchronous juice(html, options). Without options, uses the options
   yakread used."
  [html & [opts]]
  (call "juice" (cond-> {:html html} opts (assoc :options opts))))

(defn juice-inline-content
  "Runs juice.inlineContent(html, css, options)."
  [html css & [opts]]
  (call "juiceInlineContent" {:html html :css css :options (or opts {})}))
