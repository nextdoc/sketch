(ns io.nextdoc.sketch.watcher
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hawk.core :as hawk]
            [aero.core :as aero]
            [io.nextdoc.sketch.run :as run]
            [io.nextdoc.sketch.core :as core]
            [io.nextdoc.sketch.sync :as sync]
            [malli.core :as m]
            [malli.error :as me]
            [taoensso.timbre :as log]))

(defonce watcher (atom nil))

(defn generate!
  [model-path target]
  (let [domain-meta (or (-> (io/resource model-path)
                            (aero/read-config))
                        (throw (ex-info "model not found" {:source model-path})))
        errors (me/humanize (m/explain :domain domain-meta
                                       {:registry core/model-registry}))
        data-flow-keys (->> [core/data-flow-events core/data-flow-pull-packets]
                            (mapcat (fn [source] (source domain-meta)))
                            (sort)
                            (vec))

        new-keys (->> [core/actor-keys
                       core/state-roots
                       core/state-root-entities
                       core/errors]
                      (mapcat (fn [source] (source domain-meta)))
                      (into data-flow-keys)
                      (sort)
                      (vec))]
    (when errors
      (log/error "invalid actor model!")
      (clojure.pprint/pprint errors))

    (when-let [{:keys [source adds]} (sync/sync-model {:file-name     target
                                                       :keys-required (set new-keys)})]
      (io/make-parents target)
      (spit target source)
      (when (seq adds)
        (log/info "added" (str/join ", " (sort adds)) "to" target)))
    (log/debug "updated" target)))

(defn start!
  [{:keys [model-path registry-path]}]                      ; TODO option to reload registry after gen
  (log/with-merged-config
    (run/log-config (run/this-ns))
    (cond
      (nil? (io/resource model-path))
      (log/warn "model not found" model-path)
      @watcher
      (log/warn "Already watching!")
      :else
      (do
        (->> [{:paths   [(str (io/file (io/resource model-path)))]
               :handler (fn [ctx _]
                          (log/with-merged-config
                            (run/log-config (run/this-ns))
                            (log/info "Sketch registry sync...")
                            (try
                              (#'generate! model-path registry-path)
                              (log/info "Sketch registry sync complete!")
                              (catch Throwable t
                                (.printStackTrace t)
                                (log/error t)
                                (log/warn "Sketch registry sync failed!"))))
                          ctx)}]
             (hawk/watch!)
             (reset! watcher))
        (println "Started!")))))

(defn stop!
  []
  (when @watcher
    (hawk/stop! @watcher)
    (reset! watcher nil)
    (println "Stopped!")))
