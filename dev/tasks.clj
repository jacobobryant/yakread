(ns tasks
  (:require [com.biffweb.tasks :as tasks]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [com.biffweb.tasks.lazy.com.biffweb.config :as config]
            [com.biffweb.tasks.lazy.babashka.process :as process]))

(def config (delay (config/use-aero-config {:biff.config/skip-validation true})))

;; modified version of prod-repl task that uses autossh (restarts the ssh connection automatically when it dies)
(defn prod-repl
  "Opens an SSH tunnel so you can connect to the server via nREPL."
  []
  (let [{:keys [biff.tasks/server biff.nrepl/port]} @config
        cmd (if (process/shell {} "which" "autossh")
              "autossh"
              "ssh")]
    (println "Connect to nrepl port" port)
    (spit ".nrepl-port" port)
    (try
      (process/shell {} cmd "-NL" (str port ":localhost:" port) (str "root@" server))
      (catch Exception e
        (prn e))))
  (Thread/sleep 1)
  (recur))

(defn test-stripe []
  (println "Run `stripe login` if this fails")
  (process/shell {} "stripe" "listen" "--forward-to" "localhost:8080/stripe/webhook"))

(defn fn-deploy []
  (process/shell {} "doctl" "serverless" "deploy" "cloud-fns"))

(defn javac []
  (sh/sh "javac"
         "--release" "17"
         "-cp" (:out (sh/sh "clj" "-Spath"))
         "-d" "target/classes"
         "java/com/yakread/AverageRating.java"
         "-Xlint:-options"))

(defn dev []
  ;; NOTE this won't be on the classpath on the first run.
  (javac)
  (tasks/dev))

;;;; Deployment ================================================================
;; Mirrors com.biffweb/tasks 2.x: the server has a git checkout at
;; /home/<deployment-name>/repo (receive.denyCurrentBranch=updateInstead) and a
;; systemd service named <deployment-name> that the deployment user may restart.

(defn- deploy-ctx []
  (let [{:yakread.deploy/keys [deployment-name deploy-host untracked-files]} @config]
    {:target (str deployment-name "@" deploy-host)
     :repo   (str "/home/" deployment-name "/repo")
     :service deployment-name
     :untracked-files untracked-files}))

(defn- sh-quote [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn- ssh! [{:keys [target]} command]
  (process/shell {} "ssh" target (str "sh -lc " (sh-quote command))))

(defn- git-out [& args]
  (let [{:keys [exit out err]} (apply sh/sh "git" args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " err) {})))
    (str/trim out)))

(defn- restart! [{:keys [service] :as ctx}]
  (ssh! ctx (str "sudo systemctl reset-failed " (sh-quote (str service ".service"))
                 " || true; sudo systemctl restart " (sh-quote service))))

(defn deploy
  "Deploys the current branch: git push to the server, upload untracked files
   (CSS, config.prod.env -> config.env), then restart the service.

   Requires a clean worktree."
  []
  (let [{:keys [target repo untracked-files] :as ctx} (deploy-ctx)
        branch (git-out "branch" "--show-current")]
    (when (str/blank? branch)
      (throw (ex-info "Deploy requires a branch checkout; HEAD is detached." {})))
    (when-not (str/blank? (git-out "status" "--porcelain"))
      (throw (ex-info "Deploy requires a clean worktree." {})))
    (when-not (.exists (io/file "config.prod.env"))
      (throw (ex-info "Missing config.prod.env (it is uploaded as config.env)." {})))
    (javac)
    (tasks/css "--minify")
    (ssh! ctx (str "git -C " (sh-quote repo) " config receive.denyCurrentBranch updateInstead && "
                   "if ! git -C " (sh-quote repo) " symbolic-ref HEAD >/dev/null 2>&1; then "
                   "git -C " (sh-quote repo) " checkout -B " (sh-quote branch) "; fi"))
    (process/shell {} "git" "push" "--force" (str "ssh://" target repo) (str "HEAD:" branch))
    (ssh! ctx (str "git -C " (sh-quote repo) " checkout -f " (sh-quote branch)))
    (doseq [[src dest] untracked-files
            :when (.exists (io/file src))
            :let [dest-path (str repo "/" dest)]]
      (ssh! ctx (str "mkdir -p " (sh-quote (.getParent (io/file dest-path)))))
      (process/shell {} "scp" "-q" src (str target ":" dest-path)))
    (restart! ctx)
    (println "Deployed" branch "to" target)))

(defn restart
  "Restarts the app's systemd service on the server."
  []
  (restart! (deploy-ctx)))

(defn logs
  "Tails the app's logs on the server."
  ([] (logs "300"))
  ([n-lines]
   (ssh! (deploy-ctx) (str "journalctl -u " (sh-quote (:service (deploy-ctx)))
                           " -f -n " (sh-quote n-lines)))))

;; Tasks should be vars (#'hello instead of hello) so that `clj -Mdev help` can
;; print their docstrings.
(def custom-tasks
  {"prod-repl"   #'prod-repl
   "test-stripe" #'test-stripe
   "dev"         #'dev
   "deploy"      #'deploy
   "restart"     #'restart
   "logs"        #'logs
   "fn-deploy"   #'fn-deploy})

(def tasks (merge tasks/tasks custom-tasks))
