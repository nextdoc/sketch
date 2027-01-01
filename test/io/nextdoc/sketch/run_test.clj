(ns io.nextdoc.sketch.run-test
  (:require [clojure.test :refer :all]
            [io.nextdoc.sketch.run :as run]
            [io.nextdoc.sketch.state :as state]))

(deftest store-type-checked-before-first-use
  (let [db {:id :db :type :database :entities #{:user}}
        env {:id :env :type :associative :entities #{:config}}
        model {:locations {:app {:state {:db db :env env}}}}
        make-store #(state/state-store-with-context {:id % :model-parsed model})]
    (doseq [[impl meta] [[(make-store :env) db] [(make-store :db) env]]]
      (is (= (select-keys meta [:id :type])
             (try (run/state-store-wrapped impl meta)
                  (catch clojure.lang.ExceptionInfo ex (ex-data ex))))))
    (let [system (atom run/empty-system)
          tracked (fn [store meta]
                    (-> store
                        (run/state-store-wrapped meta)
                        (run/tracking-state-store (:id meta) :app/actor system)))
          lookup (tracked (make-store :env) env)
          database (tracked (make-store :db) db)]
      (is (not (satisfies? state/StateDatabase lookup)))
      (is (not (satisfies? state/StateAssociative database)))
      (is (= {:users #{}} (state/as-map database)))
      (is (= {} (state/as-lookup lookup)))
      (is (empty? (:actor-state-usage @system)))
      (state/put-value! lookup :key "value")
      (state/put-record! database :users {:id 1})
      (is (= {:app/actor #{:db :env}} (:actor-state-usage @system)))
      (testing "a legacy dual store only exposes the declared operations to the actor"
        (let [legacy (state/atom-state-store)]
          (is (not (satisfies? state/StateDatabase (tracked legacy env))))
          (is (= {} (state/as-map legacy)) "no database tables for associative entities"))
        (is (not (satisfies? state/StateAssociative (tracked (state/atom-state-store) db))))))))

(defn- use-core-data []
  {:actor :iphone/weather-app
   :action "access Core Data"
   :handler (fn [_] (is false "a mismatched store reached the handler"))})

(deftest reject-a-mismatched-factory-before-the-handler
  (doseq [factory-key [:state-store :state-store-context]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match the model"
                          (run/run-steps! {:model "mobile_weather_app/weather-model.edn"
                                           :steps [#'use-core-data]
                                           factory-key (fn [_] (state/atom-associative-store))})))))

(deftest tracking-state-store-test
  (testing "tracking-state-store records actor access to state stores"
    (let [system (atom run/empty-system)
          ;; Create underlying store
          underlying-store (state/atom-state-store)
          _ (state/create-table underlying-store :users)

          ;; Create tracking wrapper for actor :aws/lambda
          lambda-store (run/tracking-state-store underlying-store :ddb :aws/lambda system)

          ;; Create tracking wrapper for actor :aws/sqs-worker (same underlying store)
          sqs-store (run/tracking-state-store underlying-store :ddb :aws/sqs-worker system)]

      ;; Initially no usage recorded
      (is (= {} (:actor-state-usage @system)))

      ;; Lambda writes a record
      (state/put-record! lambda-store :users {:id 1 :name "Alice"})
      (is (= {:aws/lambda #{:ddb}} (:actor-state-usage @system))
          "Lambda access should be recorded")

      ;; SQS worker queries the same store
      (state/query sqs-store :users (constantly true))
      (is (= {:aws/lambda #{:ddb}
              :aws/sqs-worker #{:ddb}}
             (:actor-state-usage @system))
          "SQS worker access should also be recorded")

      ;; Underlying data is shared
      (is (= [{:id 1 :name "Alice"}] (state/query sqs-store :users (constantly true)))
          "SQS worker should see data written by Lambda"))))

(deftest tracking-multiple-stores-test
  (testing "tracking correctly records access to different state stores"
    (let [system (atom run/empty-system)
          ;; Create two underlying stores
          ddb-store (state/atom-state-store)
          env-store (state/atom-state-store)
          _ (state/create-table ddb-store :users)

          ;; Lambda gets tracking wrappers for both stores
          lambda-ddb (run/tracking-state-store ddb-store :ddb :aws/lambda system)
          lambda-env (run/tracking-state-store env-store :env :aws/lambda system)

          ;; SQS worker only gets wrapper for ddb
          sqs-ddb (run/tracking-state-store ddb-store :ddb :aws/sqs-worker system)]

      ;; Lambda accesses both stores
      (state/put-record! lambda-ddb :users {:id 1 :name "Alice"})
      (state/put-value! lambda-env "API_KEY" "secret")

      ;; SQS worker only accesses ddb
      (state/query sqs-ddb :users (constantly true))

      ;; Verify tracking
      (is (= {:aws/lambda #{:ddb :env}
              :aws/sqs-worker #{:ddb}}
             (:actor-state-usage @system))
          "Each actor should only show stores they actually accessed"))))

(deftest tracking-no-duplicate-recording-test
  (testing "multiple accesses to same store don't create duplicates"
    (let [system (atom run/empty-system)
          underlying-store (state/atom-state-store)
          _ (state/create-table underlying-store :users)
          tracked-store (run/tracking-state-store underlying-store :ddb :aws/lambda system)]

      ;; Multiple operations on same store
      (state/put-record! tracked-store :users {:id 1 :name "Alice"})
      (state/put-record! tracked-store :users {:id 2 :name "Bob"})
      (state/query tracked-store :users (constantly true))
      (state/get-record tracked-store :users 1)

      ;; Should still just have one entry (set semantics)
      (is (= {:aws/lambda #{:ddb}} (:actor-state-usage @system))))))
