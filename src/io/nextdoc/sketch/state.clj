(ns ^{:doc "Emulation of persisted state for tests"}
  io.nextdoc.sketch.state
  (:require
    [com.rpl.specter :refer [ALL MAP-VALS select select-first]]))

(defprotocol StateDatabase
  "operations that a typical database can perform"
  (create-table [this entity-type]
    "Creates a new table for the given entity type if it doesn't exist")
  (get-record [this entity-type id]
    "Retrieves a record by its primary key value. For a composite primary key, id is a vector of values in key order.")
  (query [this entity-type predicate]
    "Returns all records from entity type table that match the predicate. Records returned include :id.")
  (put-record! [this entity-type value]
    "Stores a record in the entity type table")
  (delete-record! [this entity-type id]
    "Removes the record with the given primary key value. For a composite primary key, id is a vector of values in key order.")
  (clear! [this]
    "Removes all records from all tables")
  (as-map [this]
    "Returns the entire database state as a nested map"))

(defprotocol StateAssociative
  "operations that a typical lookup data-structure can perform"
  (get-value [this id]
    "Retrieves a value by its ID from the lookup store")
  (put-value! [this id value]
    "Stores a value with the given ID in the lookup store")
  (delete-value! [this id]
    "Removes the value with the given ID from the lookup store")
  (as-lookup [this]
    "Returns the entire lookup store state as a map"))

(defn atom-associative-store
  "Create a lookup store implementing only StateAssociative."
  []
  (let [lookup (atom {})]
    (reify StateAssociative
      (get-value [_ id] (get @lookup id))
      (put-value! [_ id value] (swap! lookup assoc id value))
      (delete-value! [_ id] (swap! lookup dissoc id))
      (as-lookup [_] @lookup))))

(defn atom-database-store
  "Create a database using this store's entity-to-primary-key map."
  ([] (atom-database-store {}))
  ([primary-keys]
   (let [database (atom {})
         database-primary-keyword (fn [entity-type] (get primary-keys entity-type :id))
         record-key-fn (fn [entity-type]
                         (let [pk (database-primary-keyword entity-type)]
                           (if (vector? pk) (apply juxt pk) pk)))]
     (reify
       StateDatabase
       (create-table [_ entity-type]
         (when (nil? (get @database entity-type))
           (swap! database assoc entity-type #{})))
       (get-record [_ entity-type primary-key]
         (select-first [entity-type ALL (comp #{primary-key} (record-key-fn entity-type))] @database))
       (query [_ entity-type predicate]
         (select [entity-type ALL predicate] @database))
       (put-record! [_ entity-type record]
         ;; Check if table exists
         (when-not (contains? @database entity-type)
           (throw (ex-info "Table does not exist" {:entity-type entity-type})))
         ;; Check if record has primary key
         (let [primary-keyword (database-primary-keyword entity-type)
               key-fn (record-key-fn entity-type)]
           (when-not (every? #(contains? record %) (if (vector? primary-keyword) primary-keyword [primary-keyword]))
             (throw (ex-info "Record must have a primary key" {:key    primary-keyword
                                                               :record record})))
           (swap! database update entity-type
                  (fn upsert-by-id [db]
                    (conj
                      (->> db
                           (remove (comp #{(key-fn record)} key-fn))
                           (set))
                      record)))))
       (delete-record! [_ entity-type primary-key]
         (let [key-fn (record-key-fn entity-type)]
           (swap! database update entity-type (fn [db]
                                                (->> db (remove (comp #{primary-key} key-fn)) set)))))
       (clear! [_] (reset! database {}))
       (as-map [_] @database)))))

(defn combined-store
  "Adapter for callers that used both protocols before a model selected the store type."
  [database lookup]
  (reify
    StateAssociative
    (get-value [_ id] (get-value lookup id))
    (put-value! [_ id value] (put-value! lookup id value))
    (delete-value! [_ id] (delete-value! lookup id))
    (as-lookup [_] (as-lookup lookup))
    StateDatabase
    (create-table [_ entity] (create-table database entity))
    (get-record [_ entity id] (get-record database entity id))
    (query [_ entity predicate] (query database entity predicate))
    (put-record! [_ entity record] (put-record! database entity record))
    (delete-record! [_ entity id] (delete-record! database entity id))
    (clear! [_] (clear! database))
    (as-map [_] (as-map database))))

(defn atom-state-store
  "Legacy dual store. Use state-store-with-context to select a protocol from the model."
  ([] (atom-state-store {}))
  ([{:keys [state-id primary-keys]}]
   (combined-store (atom-database-store (get primary-keys state-id))
                   (atom-associative-store))))

(defn state-store-with-context
  "Create the kind of store declared in the model, with its own primary keys."
  [{:keys [id model-parsed]}]
  (let [store (select-first [:locations MAP-VALS :state MAP-VALS #(= id (:id %))] model-parsed)]
    (case (:type store)
      :database (atom-database-store (:primary-keys store))
      :associative (atom-associative-store)
      (throw (ex-info "unknown state store or type" {:id id :type (:type store)})))))
