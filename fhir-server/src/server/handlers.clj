(ns server.handlers
  (:require [fhir-store.protocol :as db]
            [fhir-terminology.protocol :as terminology]
            [server.narrative :as narrative]
            [malli.core :as m]
            [malli.transform :as mt]
            [clojure.string :as str]
            [com.breezeehr.fhir-json-transform :as fjt]
            [server.compartment :as compartment]
            [server.json-patch :as json-patch]
            [jsonista.core :as json]
            [server.search-registry :as sr]
            [server.smart-discovery :as sd]
            [server.temporal :as tmp]
            [taoensso.telemere :as t]
            [fhir-store.trace :as ftrace]))

(defn- write-opts
  "The opts for a store write made for `req`: `opts` (an `:if-match`, say),
   plus the host's `:tx-metadata` stamp when the router was given a producer
   (`server.router/wrap-tx-metadata`) and `store` keeps a stamp. nil when there
   is neither, so the plain arity is kept: a decorator forwards the opts arity
   only for non-nil opts, and a store without an opts arity on a verb would
   throw on it."
  [req store opts]
  (let [produce (:fhir/tx-metadata req)
        stamp   (when (and produce (db/supports-tx-metadata? store))
                  (produce req))]
    (not-empty (cond-> (or opts {}) stamp (assoc :tx-metadata stamp)))))

(defn- create!
  ([req store tenant-id resource-type id resource]
   (create! req store tenant-id resource-type id resource nil))
  ([req store tenant-id resource-type id resource base-opts]
   (if-let [opts (write-opts req store base-opts)]
     (db/create-resource store tenant-id resource-type id resource opts)
     (db/create-resource store tenant-id resource-type id resource))))

(defn- update!
  ([req store tenant-id resource-type id resource]
   (update! req store tenant-id resource-type id resource nil))
  ([req store tenant-id resource-type id resource base-opts]
   (if-let [opts (write-opts req store base-opts)]
     (db/update-resource store tenant-id resource-type id resource opts)
     (db/update-resource store tenant-id resource-type id resource))))

(defn- delete!
  ([req store tenant-id resource-type id]
   (delete! req store tenant-id resource-type id nil))
  ([req store tenant-id resource-type id base-opts]
   (if-let [opts (write-opts req store base-opts)]
     (db/delete-resource store tenant-id resource-type id opts)
     (db/delete-resource store tenant-id resource-type id))))

(defn- transact-transaction!
  [req store tenant-id entries]
  (if-let [opts (write-opts req store nil)]
    (db/transact-transaction store tenant-id entries opts)
    (db/transact-transaction store tenant-id entries)))

(defn- transact-bundle!
  [req store tenant-id entries]
  (if-let [opts (write-opts req store nil)]
    (db/transact-bundle store tenant-id entries opts)
    (db/transact-bundle store tenant-id entries)))

(defn fhir-base
  "The FHIR base `req` was addressed to, as a path: the mount prefix a host
   stripped before routing (Ring's `:context`), then the tenant the URL names.
   Every URL a response carries -- Bundle links, `fullUrl`s, `Location` -- is
   built on it, so a client can follow it back through the path it used.

   The tenant comes from the router's match rather than `:path-params`, because
   the two can differ on purpose: a host may answer a type from another
   tenant's store by rewriting `:path-params :tenant-id` after routing, and the
   store tenant is not an address the client can reach."
  [req]
  (str (:context req) "/"
       (or (get-in req [:reitit.core/match :path-params :tenant-id])
           (get-in req [:path-params :tenant-id]))
       "/fhir"))

(defn- forwarded-header
  "The first value of a forwarded header: each proxy on the path appends its
   own after a comma, and the first is what the client addressed."
  [req header]
  (some-> (get-in req [:headers header]) (str/split #",") first str/trim not-empty))

(defn absolute-fhir-base
  "[[fhir-base]] as an absolute URL, its scheme and host taken from the
   request and overridden by `X-Forwarded-Proto` / `X-Forwarded-Host`, so a
   server behind a proxy states the address its clients reached."
  [req]
  (str (or (forwarded-header req "x-forwarded-proto")
           (some-> (:scheme req) name)
           "https")
       "://"
       (or (forwarded-header req "x-forwarded-host")
           (get-in req [:headers "host"])
           "localhost")
       (fhir-base req)))

(defn- gone-response [resource-type id]
  {:status 410
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "deleted"
                   :diagnostics (str resource-type "/" id " has been deleted")}]}})

(defn- not-found-response [resource-type id]
  {:status 404
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "not-found"
                   :diagnostics (str resource-type "/" id " not found")}]}})

(defn- invalid-param-response
  "Return a 400 OperationOutcome for an invalid query parameter value."
  [param-name value reason]
  {:status 400
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "invalid"
                   :diagnostics (str "Invalid value for " param-name ": '"
                                     value "' — " reason)}]}})

;; ---------------------------------------------------------------------------
;; Unsupported search parameters (FHIR R4B §3.1.1.4, "Handling Errors")
;; ---------------------------------------------------------------------------
;;
;; A search parameter this resource type does not declare cannot be turned into
;; a query constraint. Silently discarding it turns a filtered search into an
;; unfiltered one, so the constraint is never dropped without saying so:
;; type-level search rejects the request unless the client opts into
;; `Prefer: handling=lenient`, in which case the Bundle carries an
;; OperationOutcome warning naming what was ignored. Conditional interactions
;; select a resource to mutate and have no lenient mode at all — they always
;; fail closed.

(defn- prefer-handling
  "The `handling=` directive of the request's Prefer header: :strict, :lenient,
   or nil when absent or unrecognized."
  [req]
  (when-let [header (get-in req [:headers "prefer"])]
    (when-let [m (re-find #"handling=(strict|lenient)" header)]
      (keyword (second m)))))

(defn- operation-definition-url
  "Canonical for a CapabilityStatement operation entry.

   An operation config may state its own `:definition`, and a deployment-defined
   operation SHOULD: it is not an HL7 operation, so advertising an hl7.org
   canonical for it asserts conformance to a definition that does not exist.

   Otherwise derive the base-spec canonical from the resource type. This used to
   be hardcoded to ValueSet, which was invisible while ValueSet was the only
   type carrying operations -- every other type would have advertised
   `ValueSet-<op>` for its own operations."
  [resource-type op-name op-config]
  (or (:definition op-config)
      (str "http://hl7.org/fhir/OperationDefinition/"
           resource-type "-" (subs op-name 1))))

(defn- unsupported-params-issues
  [resource-type severity param-names]
  (mapv (fn [p]
          {:severity severity
           :code "not-supported"
           :details {:text (str "Unknown search parameter \"" p "\" for resource type "
                                resource-type)}
           :diagnostics (str "Search parameter \"" p "\" is not one of the parameters "
                             resource-type " declares in the server's CapabilityStatement, "
                             "so it cannot restrict the result set. Remove it, or resend "
                             "with the header 'Prefer: handling=lenient' to have it "
                             "ignored.")})
        param-names))

(defn- unsupported-params-response
  "400 OperationOutcome naming every search parameter `resource-type` cannot
   honour."
  [resource-type param-names]
  {:status 400
   :headers {"Prefer" "handling=strict"}
   :body {:resourceType "OperationOutcome"
          :issue (unsupported-params-issues resource-type "error" param-names)}})

(defn- unsupported-params-entry
  "A Bundle entry carrying the `handling=lenient` warning for the parameters
   that were ignored. FHIR R4B §3.1.1.4 requires the outcome to travel in the
   searchset itself, with search.mode = \"outcome\"."
  [base-url resource-type param-names]
  {:fullUrl (str base-url "/_search-outcome")
   :resource {:resourceType "OperationOutcome"
              :issue (unsupported-params-issues resource-type "warning" param-names)}
   :search {:mode "outcome"}})

(defn- conditional-criteria-error
  "The 400 response for a conditional interaction whose criteria this resource
   type cannot honour, or nil when the criteria are fully supported. Missing
   criteria are an error too: a conditional interaction with nothing to match
   on would select an arbitrary resource to update or delete."
  [resource-type registry params]
  (let [unsupported (sr/unsupported-filter-params registry params)]
    (cond
      (seq unsupported)
      (unsupported-params-response resource-type unsupported)

      (empty? (sr/filter-params params))
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "invalid"
                       :diagnostics (str "Conditional interactions on " resource-type
                                         " require at least one search parameter")}]}})))

(defn- parse-non-negative-int
  "Parse a string as a non-negative integer. Returns the integer on success,
   or an error map {:error response} on failure."
  [param-name s]
  (let [n (when (string? s) (parse-long s))]
    (cond
      (nil? n)
      {:error (invalid-param-response param-name s "must be a non-negative integer")}

      (neg? n)
      {:error (invalid-param-response param-name s "must not be negative")}

      :else n)))

(def ^:private version-id-pattern
  "FHIR `id`, which is what a `meta.versionId` is (R4B §4.2.1)."
  #"[A-Za-z0-9\-\.]{1,64}")

(defn- etag-version
  "The version id carried by one ETag token — weak `W/\"7\"`, strong `\"7\"`,
   or the bare `7` some clients send — or nil when the token is not a
   version id at all. The weak prefix is case-sensitive per RFC 7232 §2.3."
  [token]
  (let [v (or (second (re-matches #"W/\"(.*)\"" token))
              (second (re-matches #"\"(.*)\"" token))
              token)]
    (when (re-matches version-id-pattern v) v)))

(defn- invalid-if-match-response
  "Return a 400 OperationOutcome for an If-Match header this server cannot
   act on."
  [value reason]
  {:status 400
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "invalid"
                   :diagnostics (str "Invalid If-Match header: '" value "' — " reason
                                     ". Expected a single ETag (W/\"1\" or \"1\"), "
                                     "a bare version id (1), or *.")}]}})

(defn- parse-if-match
  "The version guard an If-Match header asks for: a version id string,
   `db/if-match-any` for `*`, nil when the client sent no header at all, or
   `{:error <400 response>}` when it sent one this server cannot act on.

   Never nil for a header that is present. Silently dropping a precondition
   is worse than refusing it: the client believes it performed a conditional
   write, so a lost update comes back looking like a success. 400 rather
   than 412 because the fault is in the request's syntax, not in the
   resource's state — a 412 would send the client re-reading and retrying a
   request it can never get past."
  [request]
  (when-some [raw (get-in request [:headers "if-match"])]
    (let [value (str/trim raw)]
      (cond
        (str/blank? value)
        {:error (invalid-if-match-response raw "the header is empty")}

        (= "*" value)
        db/if-match-any

        ;; RFC 7232 §3.1 allows a list of ETags. A store guards on one
        ;; version, and quietly taking the first would drop the rest of what
        ;; the client asked for, so say so instead.
        (str/includes? value ",")
        {:error (invalid-if-match-response
                  raw "this server guards on a single ETag, not a list")}

        :else
        (or (etag-version value)
            {:error (invalid-if-match-response
                      raw "not a well-formed ETag or version id")})))))

(defn- parse-if-none-match
  "The version ids an If-None-Match header would be satisfied by, as a set,
   or `:any` for `*`. nil when the client sent no header.

   Unlike If-Match this tolerates what it cannot read, and deliberately: a
   validator this server fails to recognize costs a 304 that could have been
   served, and answering the full 200 instead is always correct. Erroring on
   it would break a plain cache-revalidating GET over a header that only
   ever saves bandwidth. A list is legal here (RFC 7232 §3.2) and cheap to
   honour — any member matching means not-modified."
  [request]
  (when-some [raw (get-in request [:headers "if-none-match"])]
    (let [value (str/trim raw)]
      (if (= "*" value)
        :any
        (not-empty (into #{} (keep (comp etag-version str/trim))
                         (str/split value #",")))))))

(defn- parse-write-if-none-match
  "What an If-None-Match header asks of a PUT: `:any` for `*` (create the
   resource only if it does not exist, FHIR conditional create by PUT), nil
   when the client sent none, or `{:error <400 response>}` for any other
   value.

   Strict, unlike the read-side `parse-if-none-match`: on a write the header
   is a precondition, and one ignored turns a create-only PUT into an
   overwrite."
  [request]
  (when-some [raw (get-in request [:headers "if-none-match"])]
    (if (= "*" (str/trim raw))
      :any
      {:error {:status 400
               :body {:resourceType "OperationOutcome"
                      :issue [{:severity "error"
                               :code "not-supported"
                               :diagnostics (str "Invalid If-None-Match header on a PUT: '" raw
                                                 "'. This server accepts only *, meaning create "
                                                 "the resource only if it does not exist.")}]}}})))

(defn- update-create-opts
  "The opts of a PUT that creates the resource at the id the client chose:
   `:update-create?` so a lifecycle can tell it from a POST, and the client's
   `:if-none-match`."
  [if-none-match]
  (cond-> {:update-create? true}
    if-none-match (assoc :if-none-match if-none-match)))

(defn- resource-exists-response [resource-type id actual]
  {:status 412
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "conflict"
                   :diagnostics (str "If-None-Match: * failed: " resource-type "/" id
                                     " exists, at version " actual)}]}})

(defn- parse-if-modified-since
  "Parse If-Modified-Since header as Instant."
  [request]
  (when-let [header (get-in request [:headers "if-modified-since"])]
    (try
      (.toInstant
        (java.time.ZonedDateTime/parse header
          java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME))
      (catch Exception _ nil))))

(defn- not-modified? [resource request]
  (let [vid (get-in resource [:meta :versionId])
        last-updated (get-in resource [:meta :lastUpdated])
        if-none-match (parse-if-none-match request)
        if-modified-since (parse-if-modified-since request)]
    (or (and vid (or (= :any if-none-match)
                     (contains? if-none-match vid)))
        (and if-modified-since last-updated
             (let [updated-instant (if (string? last-updated)
                                     (java.time.Instant/parse last-updated)
                                     last-updated)]
               (not (.isAfter updated-instant if-modified-since)))))))

(defn- precondition-failed-response [resource-type id expected actual]
  {:status 412
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "conflict"
                   :diagnostics (str "Version mismatch for " resource-type "/" id
                                     ": expected " expected ", current is " actual)}]}})

(defn read-resource
  "Handler for GET /[type]/:id RESTful interaction."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        res (db/read-resource store tenant-id (keyword resource-type) id)]
    (if res
      (if (not-modified? res req)
        {:status 304 :body nil}
        {:status 200 :body (narrative/present-response req :read resource-type res)})
      (if (db/resource-deleted? store tenant-id (keyword resource-type) id)
        (gone-response resource-type id)
        (not-found-response resource-type id)))))

(defn vread-resource
  "Handler for GET /[type]/:id/_history/:vid RESTful interaction."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        vid (-> req :path-params :vid)
        res (db/vread-resource store tenant-id (keyword resource-type) id vid)]
    (cond
      (nil? res)
      (not-found-response resource-type (str id "/_history/" vid))

      (not-modified? res req)
      {:status 304 :body nil}

      :else
      {:status 200 :body (narrative/present-response req :vread resource-type res)})))

(defn- operation-needs-id-response [resource-type op]
  {:status 400
   :body {:resourceType "OperationOutcome"
          :issue [{:severity "error"
                   :code "invalid"
                   :diagnostics (str op " on " resource-type
                                 " is an instance-level operation: call it as "
                                 resource-type "/[id]/" op ".")}]}})

(defn resource-as-of
  "Handler for GET /[type]/[id]/$as-of — the resource at a point in time.

   At least one temporal selector is required. A plain `$as-of` with no
   selectors would return current state, which is what a misspelled parameter
   name also produces — and a silently-current answer to a historical question
   is the failure this operation exists to make impossible. On the search path
   the registry catches a misspelling; here this check is the equivalent."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        params (or (:query-params req) {})
        {requested-basis :basis basis-error :error} (tmp/parse-basis params)]
    (cond
      (nil? id) (operation-needs-id-response resource-type "$as-of")
      basis-error basis-error

      (nil? requested-basis)
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "invalid"
                       :diagnostics (str "$as-of requires at least one of _asOf "
                                         "(system time) or _validAt (valid time). "
                                         "For current state, read the resource directly.")}]}}

      :else
      (or (tmp/unsupported-axis-response store resource-type requested-basis)
          (let [basis (tmp/resolve-basis store tenant-id requested-basis)
                res (db/read-as-of store tenant-id (keyword resource-type) id basis)]
            (if res
              ;; Presented before the basis is stamped: the lifecycle sees the
              ;; stored resource, and the basis tags are the server's
              ;; statement, which presentation cannot remove.
              {:status 200
               :body (tmp/stamp-basis (narrative/present-response req :as-of resource-type res)
                                      basis
                                      (tmp/request-canonicals req))}
              (not-found-response resource-type
                                  (str id " at the requested point in time"))))))))

(defn resource-timeline
  "Handler for GET /[type]/[id]/$timeline — every version of one resource.

   Returns a history Bundle whose entries carry the temporal bounds of each
   version as extensions. Valid-time bounds appear only on a store that has
   that axis; see `server.temporal/timeline-entry` for why absent beats null."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)]
    (cond
      (nil? id) (operation-needs-id-response resource-type "$timeline")

      (not (satisfies? db/ITemporalReadStore store))
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "not-supported"
                       :diagnostics (str "$timeline needs a store with point-in-time "
                                         "reads; this deployment's store provides none.")}]}}

      :else
      (let [rows (db/resource-timeline store tenant-id (keyword resource-type) id nil)]
        (if (seq rows)
          {:status 200
           :body (narrative/present-bundle-response
                  req :timeline
                  (tmp/timeline-bundle (str (fhir-base req) "/" resource-type)
                                       (db/temporal-axes store)
                                       (tmp/request-canonicals req)
                                       rows))}
          (not-found-response resource-type id))))))

(defn update-resource
  "Handler for PUT /[type]/:id RESTful interaction.
   The store enforces optimistic concurrency atomically when :if-match is
   supplied in opts; we no longer do a pre-read comparison here (TOCTOU)."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        ;; Narrative is derived at the BINDING, not at each db/... call, so all
        ;; three write branches below (If-Match update, plain update,
        ;; upsert-create) are covered by one edit -- and so is any branch added
        ;; later.
        resource-body (narrative/ensure-narrative (:fhir/narrative req)
                                                  resource-type
                                                  (get-in req [:parameters :body]))
        body-id (:id resource-body)
        expected-version (parse-if-match req)
        if-none-match (parse-write-if-none-match req)]
    (cond
      ;; An If-Match we cannot act on is refused before anything is written.
      ;; Falling through to the unconditional path below would turn the
      ;; client's guard into a lost update.
      (:error expected-version) (:error expected-version)
      (:error if-none-match) (:error if-none-match)

      (and expected-version if-none-match)
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "invalid"
                       :diagnostics (str "If-Match and If-None-Match: * contradict each other: "
                                         "one updates an existing resource, the other creates "
                                         "a missing one. Send one of them.")}]}}

      (and body-id (not= body-id id))
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "invalid"
                       :diagnostics (str "Resource id in body (" body-id ") does not match URL id (" id ")")}]}}

      ;; With If-Match: delegate entirely to the store. A missing/deleted
      ;; resource, or a version mismatch, surfaces as 412 ex-info handled
      ;; by wrap-fhir-exceptions.
      expected-version
      (let [res (update! req store tenant-id (keyword resource-type) id
                         resource-body {:if-match expected-version})]
        {:status 200 :body (narrative/present-response req :update resource-type res)})

      ;; Without If-Match: preserve the create-with-client-id upsert path
      ;; for nonexistent resources. Existing resources take the normal
      ;; update path, unless the client asked to create only. A create racing
      ;; this read still meets the store's existence check, which a create
      ;; at a client's id always runs.
      :else
      (let [existing (db/read-resource store tenant-id (keyword resource-type) id)]
        (cond
          (and existing if-none-match)
          (resource-exists-response resource-type id (get-in existing [:meta :versionId]))

          existing
          (let [res (update! req store tenant-id (keyword resource-type) id resource-body)]
            {:status 200 :body (narrative/present-response req :update resource-type res)})

          :else
          (let [res (create! req store tenant-id (keyword resource-type) id resource-body
                             (update-create-opts if-none-match))
                base-url (str (fhir-base req) "/" resource-type "/" id)
                vid (get-in res [:meta :versionId])]
            {:status 201
             :headers {"Location" (str base-url "/_history/" vid)}
             :body (narrative/present-response req :update resource-type res)}))))))

(defn patch-resource
  "Handler for PATCH /[type]/:id RESTful interaction.
   Accepts a JSON Patch document (application/json-patch+json) per RFC 6902."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        patch-ops (get-in req [:parameters :body])
        expected-version (parse-if-match req)
        existing (db/read-resource store tenant-id (keyword resource-type) id)]
    (cond
      ;; Refuse an If-Match we cannot act on before patching anything; the
      ;; :else branch below would otherwise write unconditionally.
      (:error expected-version) (:error expected-version)

      ;; Missing resource with If-Match: 412 regardless of whether the read
      ;; above sees it; we're still inside the same request so it's fine to
      ;; short-circuit here for the semantics.
      (and expected-version (nil? existing))
      (precondition-failed-response resource-type id
                                    (db/if-match-label expected-version) nil)

      (nil? existing)
      {:status 404
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "not-found"
                       :diagnostics (str resource-type "/" id " not found")}]}}

      :else
      ;; Derived from the server's read-modify-write RESULT, never from the
      ;; client's RFC 6902 ops: a client op targeting /text or /text/div
      ;; therefore has no effect on the saved narrative, because the kernel
      ;; dissocs :text before rendering and re-assocs its own.
      (let [patched (narrative/ensure-narrative
                     (:fhir/narrative req)
                     resource-type
                     (json-patch/apply-patch existing patch-ops))
            opts (when expected-version {:if-match expected-version})
            result (update! req store tenant-id (keyword resource-type) id patched opts)]
        {:status 200 :body (narrative/present-response req :patch resource-type result)}))))

(defn delete-resource
  "Handler for DELETE /[type]/:id RESTful interaction."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        expected-version (parse-if-match req)]
    (cond
      ;; Refuse an If-Match we cannot act on: an unusable guard must not
      ;; turn a client-guarded delete into an unguarded one.
      (:error expected-version) (:error expected-version)

      expected-version
      (do (delete! req store tenant-id (keyword resource-type) id
                   {:if-match expected-version})
          {:status 204 :body nil})

      :else
      (do (delete! req store tenant-id (keyword resource-type) id)
          {:status 204 :body nil}))))

(defn- history-entry
  "Build a Bundle entry for a history result."
  [base resource-type res]
  (if (db/deleted-version? res)
    {:fullUrl (str base "/" resource-type "/" (:id res))
     :request {:method "DELETE"
               :url (str resource-type "/" (:id res))}
     :response {:status "204"}}
    {:fullUrl (str base "/" resource-type "/" (:id res))
     :resource res
     :request {:method (let [vid (get-in res [:meta :versionId])]
                         (if (= vid "1") "POST" "PUT"))
               :url (str resource-type "/" (:id res))}
     :response {:status "200"}}))

(defn- parse-since
  "`_since` of a history request: {:since <Instant or nil>}, or {:error <400>}
   when the value names no point in time."
  [params]
  (let [parsed (tmp/parse-since params)]
    (if (contains? parsed :invalid)
      {:error (invalid-param-response "_since" (:invalid parsed)
                                      tmp/temporal-value-expectation)}
      parsed)))

(defn- versions-since
  "The versions created at or after `since` (FHIR `_since` includes the
   instant itself), or all of them when `since` is nil. A version with no
   readable lastUpdated cannot be shown to qualify and is left out."
  [^java.time.Instant since versions]
  (if since
    (filterv (fn [v]
               (when-let [t (tmp/last-updated v)]
                 (not (.isBefore ^java.time.Instant t since))))
             versions)
    (vec versions)))

(defn- with-parsed-since
  "`params` carrying `_since` as the Instant the server read it as. A store that
   applies `_since` itself (xtdb2 binds it as a system-time bound) then filters
   on the same instant rather than re-reading the raw string by its own rules.
   Stores that ignore the parameter are covered by `versions-since`."
  [params since]
  (cond-> (dissoc params "_since" :_since)
    since (assoc "_since" since)))

(def history-max-count
  "The largest page a `_history` request (instance, type or system) is answered
   with, and the page size when `_count` is absent. A larger `_count` is
   lowered to this (FHIR lets a server return fewer than asked) and the `next`
   link pages on. Every version on a page is a full resource read, so this
   bounds the work a single request can make."
  20)

(defn- page-of
  "{:total n :versions [...]} for the page `skip`/`limit` of `versions`."
  [versions skip limit]
  {:total (count versions)
   :versions (->> versions (drop skip) (take limit) vec)})

(defn- history-versions
  "{:total n :versions [...]} for one page of an instance history: from the
   store's `history-page` when it answers one, else by paging over `history`."
  [store tenant-id resource-type id since skip limit]
  (or (db/paged-history store tenant-id resource-type id
                        {:since since :skip skip :count limit})
      (page-of (versions-since since (db/history store tenant-id resource-type id))
               skip limit)))

(defn- history-paging
  "`_count`, `_skip` and `_since` of a history request as {:limit :skip :since},
   `_count` capped at `history-max-count`, or {:error <400>}."
  [params]
  (let [count-param (or (get params "_count") (get params :_count) (str history-max-count))
        skip-param (or (get params "_skip") (get params :_skip) "0")
        limit (parse-non-negative-int "_count" (str count-param))
        skip (parse-non-negative-int "_skip" (str skip-param))
        since-param (parse-since params)]
    (if-let [err (or (:error limit) (:error skip) (:error since-param))]
      {:error err}
      {:limit (min limit history-max-count) :skip skip :since (:since since-param)})))

(defn- history-bundle
  "The history Bundle for one page: `entries` with self, next and previous
   links over `base-url`."
  [base-url {:keys [limit skip since]} total entries]
  (let [;; The Instant's own rendering is UTC and needs no URL encoding; the
        ;; raw value could carry a '+' offset, which a query string reads as a space.
        page-url (fn [skip]
                   (str base-url "?_count=" limit "&_skip=" skip
                        (when since (str "&_since=" since))))
        self-link {:relation "self" :url (page-url skip)}
        next-link (when (and (pos? limit) (< (+ skip limit) total))
                    {:relation "next" :url (page-url (+ skip limit))})
        prev-link (when (> skip 0)
                    {:relation "previous" :url (page-url (max 0 (- skip limit)))})]
    {:status 200
     :body {:resourceType "Bundle"
            :type "history"
            :total total
            :link (filterv some? [self-link next-link prev-link])
            :entry entries}}))

(defn history-instance
  "Handler for GET /[type]/:id/_history RESTful interaction."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        id (-> req :path-params :id)
        {:keys [limit skip since error] :as paging} (history-paging (or (:query-params req) {}))]
    (or error
        (let [{total :total results :versions}
              (history-versions store tenant-id (keyword resource-type) id since skip limit)]
          (history-bundle (str (fhir-base req) "/" resource-type "/" id "/_history")
                          paging total
                          (narrative/present-entries
                           req :history-instance
                           (mapv (partial history-entry (fhir-base req) resource-type) results)))))))

(defn- history-type-versions
  "{:total n :versions [...]} for one page of a type history: from the store's
   `history-type-page` when it answers one, else by paging over `history-type`."
  [store tenant-id resource-type params since skip limit]
  (or (db/paged-history-type store tenant-id resource-type
                             {:since since :skip skip :count limit})
      (page-of (versions-since since (db/history-type store tenant-id resource-type
                                                      (with-parsed-since params since)))
               skip limit)))

(defn history-type
  "Handler for GET /[type]/_history RESTful interaction."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        params (or (:query-params req) {})
        {:keys [limit skip since error] :as paging} (history-paging params)]
    (or error
        (let [{total :total results :versions}
              (history-type-versions store tenant-id (keyword resource-type) params
                                     since skip limit)]
          (history-bundle (str (fhir-base req) "/" resource-type "/_history")
                          paging total
                          (narrative/present-entries
                           req :history-type
                           (mapv (partial history-entry (fhir-base req) resource-type) results)))))))

(defn- parse-query-string
  "Parse a URL query string into a map of string key-value pairs."
  [qs]
  (when (and qs (not (str/blank? qs)))
    (into {}
      (map (fn [pair]
             (let [[k v] (str/split pair #"=" 2)]
               [k (or v "")])))
      (str/split qs #"&"))))

;; Per-(tenant, resource-type, normalized-search) named locks for conditional
;; create. Conditional create (POST + If-None-Exist) is otherwise TOCTOU-racy:
;; the search and the subsequent insert are not atomic, so two concurrent
;; requests with the same If-None-Exist can both observe zero matches and both
;; insert. Serializing on a stable key closes that window. Plain POSTs do not
;; touch this map.
(def ^:private conditional-create-locks (atom {}))

(defn- normalize-search-params
  "Stable serialization of search params so equivalent queries hash to the
   same lock key. Sorts entries by key name."
  [params]
  (->> params
       (map (fn [[k v]] [(name k) (str v)]))
       (sort-by first)
       vec))

(defn- conditional-create-lock
  "Return (and intern) the lock object for this conditional-create key."
  [tenant-id resource-type normalized-params]
  (let [k [tenant-id resource-type normalized-params]]
    (or (get @conditional-create-locks k)
        (-> (swap! conditional-create-locks
                   (fn [m]
                     (if (contains? m k)
                       m
                       (assoc m k (Object.)))))
            (get k)))))

(defn- do-create
  "Perform the actual resource creation, returning a 201 response. `opts` go
   to create-resource with the request's own write opts."
  [req store tenant-id resource-type resource-body opts]
  ;; One edit covers both callers: create-resource's plain path and its
  ;; If-None-Exist zero-match branch. The one-match branch returns an existing
  ;; resource without writing and must NOT be touched.
  (let [resource-body (narrative/ensure-narrative (:fhir/narrative req) resource-type resource-body)
        id (str (java.util.UUID/randomUUID))
        res (create! req store tenant-id (keyword resource-type) id resource-body opts)
        base-url (str (fhir-base req) "/" resource-type "/" id)
        vid (get-in res [:meta :versionId])]
    {:status 201
     :headers {"Location" (str base-url "/_history/" vid)}
     :body (narrative/present-response req :create resource-type res)}))

(defn create-resource
  "Handler for POST /[type] RESTful interaction.
   Supports conditional create via the If-None-Exist header (FHIR R4 §3.1.0.8.1)."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        resource-body (get-in req [:parameters :body])
        if-none-exist (get-in req [:headers "if-none-exist"])
        search-registry (:fhir/search-registry req)]
    (if if-none-exist
      ;; Conditional create: serialize search+create on a per-tenant,
      ;; per-type, per-search-param-set lock to close the TOCTOU window
      ;; described in FHIR R4 §3.1.0.8.1.
      (let [search-params (parse-query-string if-none-exist)
            normalized (normalize-search-params search-params)
            lock (conditional-create-lock tenant-id resource-type normalized)]
        (or
         (conditional-criteria-error resource-type search-registry search-params)
         (locking lock
           (let [results (db/search store tenant-id (keyword resource-type)
                                    (assoc search-params :_count 2 :_skip 0)
                                    search-registry)
                 match-count (count results)]
             (cond
               ;; The store keeps its existence check for a conditional
               ;; create, even on the id minted here.
               (zero? match-count)
               (do-create req store tenant-id resource-type resource-body nil)

               (= 1 match-count)
               {:status 200
                :body (narrative/present-response req :conditional-create resource-type
                                                  (first results))}

               :else
               {:status 412
                :body {:resourceType "OperationOutcome"
                       :issue [{:severity "error"
                                :code "duplicate"
                                :diagnostics "Conditional create found multiple matches"}]}})))))
      ;; No If-None-Exist: create normally. The id is minted here, so the
      ;; store may skip its existence check.
      (do-create req store tenant-id resource-type resource-body {:id-minted? true}))))

(defn- ensure-coll
  "Coerce a value to a collection. If already sequential, return as-is; otherwise wrap in a vector."
  [x]
  (if (sequential? x) x [x]))

(defn- reference-strings
  "EVERY FHIR reference string reachable from `val`, which may be a Reference
   map, a plain string, or an array of either.

   All of them, not the first: this replaced an `extract-reference` that folded
   an array with `some`, which is wrong for `_include`, because the columns an
   include follows are usually repeating -- an Appointment carries one
   participant per attendee, and only one of them was ever resolved."
  [val]
  (cond
    (map? val)        (when-let [r (:reference val)] [r])
    (string? val)     [val]
    (sequential? val) (mapcat reference-strings val)
    :else             nil))

(defn- column-references
  "Reference strings one search-registry column descriptor selects out of one
   resource.

   A descriptor carrying `:sub-col` names a NESTED reference: the column is a
   BackboneElement (`Appointment.participant`) and the reference lives on one of
   its fields (`.actor`), which is how `search-registry/resolve-nested-path`
   models any dotted FHIRPath. Reading `:col` alone yields the backbone elements
   themselves, which carry no `:reference` key, so an `_include` on any nested
   reference parameter contributed nothing at all -- `Appointment:actor` and
   `Encounter:participant` among them.

   A descriptor carrying `:extension-url` (and not `:extension-promoted?`) is
   the generic `extension[]` column of a SearchParameter over
   `X.extension.where(url='<url>').value`. Only the extensions with that url
   count, and their reference is `valueReference`: an Extension map has no
   `:reference` key of its own, and another Reference-valued extension on the
   same resource is not the parameter's."
  [res {:keys [col sub-col extension-url extension-promoted?]}]
  (let [v (get res (keyword col))]
    (cond
      (and extension-url (not extension-promoted?))
      (->> (cond (sequential? v) v (map? v) [v] :else nil)
           (filter #(and (map? %) (= extension-url (str (:url %)))))
           (mapcat #(reference-strings (:valueReference %))))

      sub-col
      (let [elements (cond
                       (sequential? v) v
                       (map? v)        [v]
                       :else           nil)]
        (mapcat #(reference-strings (get % (keyword sub-col))) elements))

      :else
      (reference-strings v))))

(defn- resolve-includes
  "For _include=SourceType:searchParam, follow reference fields in the primary results
   to include the referenced resources. Returns Bundle entries with search.mode=include.
   Uses the search registry to map search parameter names to actual FHIR field names,
   including the nested ones -- see [[column-references]].
   Batches all referenced resource IDs by type and resolves them in bulk via db/search
   with comma-separated _id values to avoid N+1 queries.

   The bulk read runs against the request's store, which for a patient-restricted
   token is a CompartmentFilteringStore. That is deliberate and it works:
   `server.compartment/confine` returns :passthrough for a type outside the
   compartment, naming _include targets as the case it exists for. So a patient
   token resolves the Practitioner and Organization names on its own appointments
   without any widening of what it may read directly."
  [store tenant-id base results include-params all-registries]
  (when (and (seq include-params) (seq results))
    (let [params (ensure-coll include-params)
          ;; First pass: collect all referenced resource IDs grouped by type
          ids-by-type
          (reduce
            (fn [acc include-param]
              (let [[source-type search-param] (str/split include-param #":" 2)
                    source-registry (get all-registries source-type)
                    param-descriptor (when source-registry (get source-registry search-param))
                    ;; Whole descriptors, not just their :col: a nested column
                    ;; is only readable with its :sub-col in hand. Absent a
                    ;; registry entry, fall back to a top-level field named
                    ;; after the parameter, which is what this did before.
                    columns (or (seq (:columns param-descriptor))
                                [{:col search-param}])]
                (reduce
                  (fn [acc2 res]
                    (reduce
                      (fn [acc3 column]
                        (reduce
                          (fn [acc4 ref-str]
                            (if (and (string? ref-str) (str/includes? ref-str "/"))
                              (let [[rt id] (str/split ref-str #"/" 2)]
                                (update acc4 rt (fnil conj #{}) id))
                              acc4))
                          acc3
                          (column-references res column)))
                      acc2
                      columns))
                  acc
                  results)))
            {}
            params)
          ;; Second pass: batch-fetch all resources per type with a single search call
          included-resources
          (into []
                (mapcat
                  (fn [[resource-type ids]]
                    (when (seq ids)
                      (let [registry (get all-registries resource-type)]
                        (db/search store tenant-id (keyword resource-type)
                                   {"_id" (str/join "," ids)}
                                   registry)))))
                ids-by-type)]
      (when (seq included-resources)
        (->> included-resources
             (distinct)
             (mapv (fn [res]
                     {:fullUrl (str base "/" (:resourceType res) "/" (:id res))
                      :resource res
                      :search {:mode "include"}})))))))

(defn- resolve-revincludes
  "For _revinclude=TargetType:searchParam, find resources of TargetType whose searchParam
   references any of the primary results. Returns Bundle entries with search.mode=include."
  [store tenant-id base results revinclude-params all-registries]
  (when (and (seq revinclude-params) (seq results))
    (let [params (ensure-coll revinclude-params)
          refs (keep (fn [res]
                       (when-let [rt (:resourceType res)]
                         (when-let [id (:id res)]
                           (str rt "/" id))))
                     results)]
      (when (seq refs)
        (let [target-param (str/join "," refs)]
          (->> params
               (mapcat
                 (fn [revinclude-param]
                   (let [[target-type search-param] (str/split revinclude-param #":" 2)
                         target-registry (get all-registries target-type)]
                     (when target-registry
                       (db/search store tenant-id (keyword target-type)
                                  {search-param target-param
                                   :_count (str (* 10 (count refs)))
                                   :_skip "0"}
                                  target-registry)))))
               (mapv (fn [res]
                       {:fullUrl (str base "/" (:resourceType res) "/" (:id res))
                        :resource res
                        :search {:mode "include"}}))))))))

(def ^:private paging-params
  "The parameters a searchset link states for itself. Whatever the request
   spelled them as, the link is built from the numbers the handler parsed."
  #{"_count" "_skip"})

(defn- link-params
  "The request's parameters with the paging pair removed, ready for the link
   builder to put its own back.

   The raw parameters are keyed by STRING (`\"_count\"`), and the link builder
   assocs the parsed values under KEYWORDS (`:_count`), so without this a
   request that sent `_count` at all produced `_count=25&_count=25` in its own
   self and next links. Following such a link hands the parameters middleware
   a vector of two values, which `parse-non-negative-int` refuses: the next
   link -- the only way a client is meant to reach page two -- answered 400."
  [params]
  (into {} (remove (fn [[k _]] (contains? paging-params (name k)))) params))

(defn- search-total
  "Bundle.total for a paginated searchset: how many resources the search
   MATCHES, not how many this page carries.

   Reporting the page size was the long-standing defect here -- a patient with
   73 Immunizations was told `total` 50, which is the `_count`.

   Two cases, and only one of them costs a query:

   - A short page is the last page, so `skip + page` is the exact total and no
     store call is made. Every search that fits in one page takes this branch,
     which is most of them, and it is why the counts asserted across the
     handler tests do not move.

     `text-search?` is the one search that breaks that inference, so it never
     takes this branch. A full-text store answers from an index and then reads
     each hit back from the record store, dropping any whose resource is gone
     (flotilla's `com.breezeehr.flotilla.search.store/read-page`), so its page
     can be short while the match set goes on. Reporting `skip + page` there
     would state a total the index knows to be wrong AND, through the next
     link's own short-page rule, strand every later page.
   - A full page may or may not be the last, so the count has to be asked for.
     `count-resources` is exact on every store, but fhir-store-datomic
     implements it by materialising the whole match set, so this is not free on
     a broad search.

   `_total` (FHIR R4B 3.1.1.4) is the client's control over that cost, and the
   parameter was already classified as a search result parameter without being
   honoured. `none` omits Bundle.total and never counts. `accurate` and
   `estimate` both count: this server has nothing cheaper to offer than the
   exact answer, and the spec allows an estimate to be one. Absent the
   parameter the count is made, so the default answer is a true one.

   Returns nil when no total should be reported. That distinction is the point:
   FHIR makes Bundle.total 0..1, so leaving it out asserts nothing, while a
   wrong number asserts something false."
  [store tenant-id resource-type params search-registry basis limit skip page-count
   text-search?]
  (let [requested (or (get params "_total") (get params :_total))]
    (cond
      (= "none" requested)
      nil

      (and (< page-count limit) (not text-search?))
      (+ skip page-count)

      basis
      (db/count-as-of-basis store tenant-id (keyword resource-type)
                            params search-registry basis)

      :else
      (db/count-resources store tenant-id (keyword resource-type)
                          params search-registry))))

(defn search-type
  "Handler for GET /[type] RESTful interaction.

   Parameters the resource type does not declare are rejected with a 400
   OperationOutcome. `Prefer: handling=lenient` instead ignores them and
   returns the (correspondingly wider) result set with an OperationOutcome
   warning entry naming each one, per FHIR R4B §3.1.1.4.

   The temporal selectors `_asOf` / `_validAt` (see `server.temporal`) run the
   same search against a point-in-time snapshot. They are never covered by
   handling=lenient: a snapshot the store cannot produce is refused outright,
   because answering on the remaining axis would return a different question's
   answer under the caller's parameters.

   `_text` is a capability of the store rather than of the registry: it is
   accepted only when the store advertises a full-text index for this tenant
   and type (`fhir-store.protocol/ITextSearchStore`), and otherwise treated as
   any other unsupported parameter, lenient handling included. Only this
   interaction grants it; conditional interactions and compartment search keep
   refusing it."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        raw-params (merge (or (:form-params req) {}) (or (:query-params req) {}))
        search-registry (:fhir/search-registry req)
        ;; The capability is consulted only when the request actually
        ;; carries `_text`, so an ordinary search never pays for a store
        ;; round trip it does not need.
        text-search? (boolean
                      (and (some #(sr/text-param? (name (key %))) raw-params)
                           (satisfies? db/ITextSearchStore store)
                           (db/text-searchable? store tenant-id (keyword resource-type))))
        unsupported (sr/unsupported-filter-params search-registry raw-params
                                                  {:text-search? text-search?})
        lenient? (= :lenient (prefer-handling req))

        ;; Under handling=lenient the ignored parameters are dropped from
        ;; everything downstream — the store call and the Bundle's own links —
        ;; so the self link describes the search that actually ran.
        params (if (seq unsupported)
                 (into {} (remove (fn [[k _]] (some #{(name k)} unsupported))) raw-params)
                 raw-params)

        ;; Extract _include and _revinclude before passing to search
        include-param (or (get params "_include") (get params :_include))
        revinclude (or (get params "_revinclude") (get params :_revinclude))

        ;; Ensure we have _count and _skip, defaulting to 50 and 0
        count-param (or (get params :_count) (get params "_count") "50")
        skip-param (or (get params :_skip) (get params "_skip") "0")

        limit (parse-non-negative-int "_count" (str count-param))
        skip (parse-non-negative-int "_skip" (str skip-param))

        ;; Temporal selectors: parsed, then gated against what the store's
        ;; engine actually has before any query runs.
        {requested-basis :basis basis-error :error} (tmp/parse-basis raw-params)]
    (if-let [refusal (or (when (and (seq unsupported) (not lenient?))
                           (unsupported-params-response resource-type unsupported))
                         basis-error
                         (tmp/unsupported-axis-response store resource-type requested-basis)
                         (:error limit)
                         (:error skip))]
      refusal
      (let [basis (when requested-basis
                    (tmp/resolve-basis store tenant-id requested-basis))
            base-url (str (fhir-base req) "/" resource-type)
            canonicals (tmp/request-canonicals req)
            outcome-entry (when (seq unsupported)
                            (unsupported-params-entry base-url resource-type unsupported))]
        (if (zero? limit)
          ;; _count=0: return total-only Bundle with no entries and no next link
          (let [total (if basis
                        (db/count-as-of-basis store tenant-id (keyword resource-type)
                                              (assoc params :_count 0 :_skip 0) search-registry basis)
                        (db/count-resources store tenant-id (keyword resource-type)
                                            (assoc params :_count 0 :_skip 0) search-registry))
                build-link (fn [new-skip]
                             (let [query-string (->> (assoc (link-params params)
                                                            :_count limit :_skip new-skip)
                                                     (map (fn [[k v]] (str (name k) "=" v)))
                                                     (clojure.string/join "&"))]
                               (str base-url "?" query-string)))
                self-link {:relation "self" :url (build-link skip)}]
            {:status 200
             :body (cond-> {:resourceType "Bundle"
                            :type "searchset"
                            :total total
                            :link [self-link]}
                     outcome-entry (assoc :entry [outcome-entry])
                     basis (tmp/stamp-basis basis canonicals))})
          ;; Normal search with pagination
          (let [search-params (assoc params :_count limit :_skip skip)
                results (if basis
                          (db/search-as-of store tenant-id (keyword resource-type)
                                           search-params search-registry basis)
                          (db/search store tenant-id (keyword resource-type)
                                     search-params search-registry))
                total (search-total store tenant-id resource-type params
                                    search-registry basis limit skip (count results)
                                    text-search?)
  
                build-link (fn [new-skip]
                             (let [query-string (->> (assoc (link-params params)
                                                            :_count limit :_skip new-skip)
                                                     (map (fn [[k v]] (str (name k) "=" v)))
                                                     (clojure.string/join "&"))]
                               (str base-url "?" query-string)))
  
                self-link {:relation "self" :url (build-link skip)}
  
                ;; A known total is what says whether a page follows this one,
                ;; and it is asked of the match set rather than of the rows
                ;; that came back. Without it a search whose match count is an
                ;; exact multiple of _count advertises a next link to an empty
                ;; page, which a client walking the links has to fetch to
                ;; discover; and reading a SHORT page as the last one strands
                ;; the remainder of a search whose store drops rows from a page
                ;; it filled (a full-text hit whose resource is gone). The page
                ;; after this one starts at `skip + limit` whatever survived in
                ;; it, because that is the window the store was asked for.
                ;; `_total=none` leaves total nil and keeps the older rule.
                next-link (when (if total
                                  (< (+ skip limit) total)
                                  (= (count results) limit))
                            {:relation "next" :url (build-link (+ skip limit))})
  
                prev-link (when (> skip 0)
                            {:relation "previous" :url (build-link (max 0 (- skip limit)))})
  
                links (filterv some? [self-link next-link prev-link])
  
                entries (mapv (fn [res]
                                {:fullUrl (str base-url "/" (:id res))
                                 :resource res
                                 :search {:mode "match"}})
                              results)
  
                all-registries (:fhir/all-registries req)
                ;; Includes follow references out of the STORED results;
                ;; presentation runs afterwards, over the finished entries.
                inc-entries (resolve-includes store tenant-id (fhir-base req) results include-param all-registries)
                revinc-entries (resolve-revincludes store tenant-id (fhir-base req) results revinclude all-registries)
  
                all-entries (narrative/present-entries
                             req :search-type
                             (cond-> entries
                               (seq inc-entries) (into inc-entries)
                               (seq revinc-entries) (into revinc-entries)
                               outcome-entry (conj outcome-entry)))]
            {:status 200
             :body (cond-> {:resourceType "Bundle"
                            :type "searchset"
                            :link links
                            :entry all-entries}
                     total (assoc :total total)
                     basis (tmp/stamp-basis basis canonicals))}))))))

(defn conditional-update
  "Handler for PUT /[type]?[search params] — conditional update."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        ;; At the binding: covers both the create branch and the update branch.
        resource-body (narrative/ensure-narrative (:fhir/narrative req)
                                                  resource-type
                                                  (get-in req [:parameters :body]))
        search-registry (:fhir/search-registry req)
        params (merge (or (:query-params req) {}) (or (:form-params req) {}))
        if-none-match (parse-write-if-none-match req)]
    (or
     (:error if-none-match)
     (conditional-criteria-error resource-type search-registry params)
     (let [results (db/search store tenant-id (keyword resource-type)
                              (assoc params :_count 2 :_skip 0) search-registry)
           match-count (count results)]
       (cond
         (and if-none-match (pos? match-count))
         (let [existing (first results)]
           (resource-exists-response resource-type (:id existing)
                                     (get-in existing [:meta :versionId])))

         (zero? match-count)
         ;; No matches: create
         (let [minted? (nil? (:id resource-body))
               id (or (:id resource-body) (str (java.util.UUID/randomUUID)))
               res (create! req store tenant-id (keyword resource-type) id resource-body
                            (if minted?
                              (cond-> {:id-minted? true}
                                if-none-match (assoc :if-none-match if-none-match))
                              (update-create-opts if-none-match)))
               base-url (str (fhir-base req) "/" resource-type "/" id)
               vid (get-in res [:meta :versionId])]
           {:status 201
            :headers {"Location" (str base-url "/_history/" vid)}
            :body (narrative/present-response req :update resource-type res)})

         (= 1 match-count)
         ;; One match: update it
         (let [existing (first results)
               id (:id existing)
               body-id (:id resource-body)]
           (if (and body-id (not= body-id id))
             {:status 400
              :body {:resourceType "OperationOutcome"
                     :issue [{:severity "error" :code "invalid"
                              :diagnostics (str "Resource id in body (" body-id ") does not match resolved id (" id ")")}]}}
             (let [res (update! req store tenant-id (keyword resource-type) id resource-body)]
               {:status 200
                :body (narrative/present-response req :update resource-type res)})))

         :else
         {:status 412
          :body {:resourceType "OperationOutcome"
                 :issue [{:severity "error" :code "duplicate"
                          :diagnostics "Conditional update matched multiple resources"}]}})))))

(defn conditional-delete
  "Handler for DELETE /[type]?[search params] — conditional delete."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        search-registry (:fhir/search-registry req)
        params (merge (or (:query-params req) {}) (or (:form-params req) {}))]
    (or
     (conditional-criteria-error resource-type search-registry params)
     (let [results (db/search store tenant-id (keyword resource-type)
                              (assoc params :_count 2 :_skip 0) search-registry)
           match-count (count results)]
       (cond
         (zero? match-count)
         {:status 204 :body nil}

         (= 1 match-count)
         (do (delete! req store tenant-id (keyword resource-type) (:id (first results)))
             {:status 204 :body nil})

         :else
         {:status 412
          :body {:resourceType "OperationOutcome"
                 :issue [{:severity "error" :code "duplicate"
                          :diagnostics "Conditional delete matched multiple resources"}]}})))))

(defn conditional-patch
  "Handler for PATCH /[type]?[search params] — conditional patch."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        resource-type (:fhir/resource-type req)
        patch-ops (get-in req [:parameters :body])
        search-registry (:fhir/search-registry req)
        params (merge (or (:query-params req) {}) (or (:form-params req) {}))]
    (or
     (conditional-criteria-error resource-type search-registry params)
     (let [results (db/search store tenant-id (keyword resource-type)
                              (assoc params :_count 2 :_skip 0) search-registry)
           match-count (count results)]
       (cond
         (zero? match-count)
         {:status 404
          :body {:resourceType "OperationOutcome"
                 :issue [{:severity "error" :code "not-found"
                          :diagnostics "Conditional patch found no matching resources"}]}}

         (= 1 match-count)
         (let [existing (first results)
               id (:id existing)
               patched (narrative/ensure-narrative
                        (:fhir/narrative req)
                        resource-type
                        (json-patch/apply-patch existing patch-ops))
               result (update! req store tenant-id (keyword resource-type) id patched)]
           {:status 200
            :body (narrative/present-response req :patch resource-type result)})

         :else
         {:status 412
          :body {:resourceType "OperationOutcome"
                 :issue [{:severity "error" :code "duplicate"
                          :diagnostics "Conditional patch matched multiple resources"}]}})))))

;; ---------------------------------------------------------------------------
;; Compartment search (FHIR R4 §3.3.1)
;; ---------------------------------------------------------------------------

(defn- compartment-confined-search
  "Runs a compartment-confined search for `rt`, applying the UNION of the R4B
   link parameters via server.compartment/confine. Returns the matching
   resources, or [] when the type is a member with no registered link parameter
   (fail closed)."
  [defs store tenant-id compartment-type compartment-id rt params registry]
  (let [outcome (compartment/confine defs compartment-type compartment-id rt params registry)]
    (cond
      (= :passthrough outcome) []
      (= :deny outcome) []
      :else (let [[_ p r] outcome]
              (db/search store tenant-id (keyword rt) p r)))))

(defn compartment-search
  "Handler for GET /:tenant-id/fhir/:compartment-type/:compartment-id/:target-type
   Searches for resources of target-type that belong to the given compartment.
   Membership is the UNION of the link parameters the compartment definitions
   in force list for each type (R4B by default; e.g. Observation via subject OR
   performer)."
  [req]
  (let [store            (:fhir/store req)
        tenant-id        (-> req :path-params :tenant-id)
        compartment-type (-> req :path-params :compartment-type)
        compartment-id   (-> req :path-params :compartment-id)
        target-type      (-> req :path-params :target-type)
        all-registries   (:fhir/all-registries req)
        defs             (compartment/request-definitions req)
        compartment-map  (get defs compartment-type)]
    (cond
      ;; Unknown compartment type
      (nil? compartment-map)
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "invalid"
                       :diagnostics (str "Unknown compartment type: " compartment-type)}]}}

      ;; Wildcard: search all resource types in the compartment
      (= target-type "*")
      (let [params  (merge (or (:query-params req) {}) (or (:form-params req) {}))
            ;; The same params are applied to every member type, so only the
            ;; ones every type honours are accepted (see `system-search`).
            unsupported (sr/unsupported-filter-params nil params)]
        (if (seq unsupported)
          (unsupported-params-response (str compartment-type " compartment search") unsupported)
          (let [entries (narrative/present-entries
                         req :compartment-search
                         (vec
                          (mapcat
                            (fn [[rt _params]]
                              (when-let [registry (get all-registries rt)]
                                (let [results (compartment-confined-search
                                                defs store tenant-id compartment-type compartment-id rt
                                                (assoc params :_count 50 :_skip 0) registry)]
                                  (mapv (fn [res]
                                          {:fullUrl  (str (fhir-base req) "/" rt "/" (:id res))
                                           :resource res
                                           :search   {:mode "match"}})
                                        results))))
                            compartment-map)))]
            {:status 200
             :body {:resourceType "Bundle"
                    :type "searchset"
                    :total (count entries)
                    :entry entries}})))

      ;; Specific target resource type
      :else
      (if (nil? (compartment/compartment-link-params defs compartment-type target-type))
        {:status 400
         :body {:resourceType "OperationOutcome"
                :issue [{:severity "error"
                         :code "invalid"
                         :diagnostics (str target-type " is not a member of the "
                                           compartment-type " compartment")}]}}
        (let [registry  (get all-registries target-type)
              params    (merge (or (:query-params req) {}) (or (:form-params req) {}))
              unsupported (sr/unsupported-filter-params registry params)]
          (if (seq unsupported)
            (unsupported-params-response target-type unsupported)
            (let [count-param (or (get params :_count) (get params "_count") "50")
                skip-param  (or (get params :_skip) (get params "_skip") "0")
                limit (if (string? count-param) (parse-long count-param) count-param)
                skip  (if (string? skip-param)  (parse-long skip-param)  skip-param)
                results (if registry
                          (compartment-confined-search
                            defs store tenant-id compartment-type compartment-id target-type
                            (assoc params :_count limit :_skip skip) registry)
                          [])
                base-url (str (fhir-base req) "/" compartment-type "/" compartment-id "/" target-type)
                entries (narrative/present-entries
                         req :compartment-search
                         (mapv (fn [res]
                                 {:fullUrl  (str (fhir-base req) "/" target-type "/" (:id res))
                                  :resource res
                                  :search   {:mode "match"}})
                               results))
                self-link {:relation "self" :url base-url}
                next-link (when (= (count results) limit)
                            {:relation "next"
                             :url (str base-url "?_count=" limit "&_skip=" (+ skip limit))})
                links (filterv some? [self-link next-link])]
            {:status 200
             :body {:resourceType "Bundle"
                    :type "searchset"
                    :total (count results)
                    :link links
                    :entry entries}})))))))

;; ---------------------------------------------------------------------------
;; $validate operation (FHIR R4 §3.1.0.11)
;; ---------------------------------------------------------------------------

(def ^:private validator-cache
  "Identity-keyed cache of compiled validators per cap-schema. cap-schema
   values come from route data (fixed at router build time), so identity
   equality is both correct and cheap."
  (java.util.concurrent.ConcurrentHashMap.))

(def ^:private explainer-cache
  "Identity-keyed cache of compiled explainers per cap-schema."
  (java.util.concurrent.ConcurrentHashMap.))

(defn- cached-validator [schema]
  (or (.get validator-cache schema)
      (let [v (m/validator schema)]
        (.putIfAbsent validator-cache schema v)
        (.get validator-cache schema))))

(defn- cached-explainer [schema]
  (or (.get explainer-cache schema)
      (let [e (m/explainer schema)]
        (.putIfAbsent explainer-cache schema e)
        (.get explainer-cache schema))))

(defn- malli-error->issue
  "Convert a single Malli error map into a FHIR OperationOutcome issue."
  [error]
  (let [path-str (when (seq (:in error))
                   (str/join "." (map #(if (integer? %) (str "[" % "]") (name %)) (:in error))))
        message (or (:message error)
                    (str "Validation failed"
                         (when (:schema error)
                           (str " against schema: " (pr-str (:schema error))))))]
    (cond-> {:severity "error"
             :code "structure"
             :diagnostics message}
      path-str (assoc :expression [path-str]))))

(defn validate-resource
  "Handler for POST /[type]/$validate operation.
   Validates a resource body against its Malli cap-schema and returns
   an OperationOutcome with validation results."
  [req]
  (let [cap-schema (:fhir/cap-schema req)
        ;; Accept either coerced body or raw body-params
        resource-body (or (get-in req [:parameters :body])
                          (:body-params req))
        resource-type (:fhir/resource-type req)]
    (cond
      (nil? resource-body)
      {:status 400
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "invalid"
                       :diagnostics "No resource body provided for validation"}]}}

      (nil? cap-schema)
      {:status 501
       :body {:resourceType "OperationOutcome"
              :issue [{:severity "error"
                       :code "not-supported"
                       :diagnostics (str "No validation schema available for " resource-type)}]}}

      :else
      (if ((cached-validator cap-schema) resource-body)
        ;; Valid — fast path, no explainer walk
        {:status 200
         :body {:resourceType "OperationOutcome"
                :issue [{:severity "information"
                         :code "informational"
                         :diagnostics "Resource is valid"}]}}
        ;; Invalid — build the explanation only on the failure branch
        (let [explanation ((cached-explainer cap-schema) resource-body)
              issues (mapv malli-error->issue (:errors explanation))]
          {:status 200
           :body {:resourceType "OperationOutcome"
                  :issue (if (seq issues)
                           issues
                           [{:severity "error"
                             :code "invalid"
                             :diagnostics "Resource failed validation"}])}})))))

;; Non-resource handlers

(defn valueset-expand
  "Handler for ValueSet $expand operation."
  [req]
  (let [terminology (:fhir/terminology req)
        store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        id (-> req :path-params :id)
        params (or (:query-params req) {})]
    (if terminology
      (try
        {:status 200
         :body (terminology/expand-valueset terminology
                 (cond-> params id (assoc :id id)))}
        (catch Exception e
          {:status (or (:fhir/status (ex-data e)) 500)
           :body {:resourceType "OperationOutcome"
                  :issue [{:severity "error" :code "exception"
                           :diagnostics (ex-message e)}]}}))
      ;; Fallback to store operations
      (let [op-fn (:valueset-expand (:operations store))]
        (if op-fn
          {:status 200 :body (op-fn store tenant-id params id)}
          {:status 501
           :body {:resourceType "OperationOutcome"
                  :issue [{:severity "error" :code "not-supported"
                           :diagnostics "ValueSet $expand not supported"}]}})))))

(defn codesystem-lookup
  "Handler for CodeSystem $lookup, which FHIR declares on CodeSystem (there is
   no ValueSet/$lookup). Reads `system` and `code` from the query.

   Without a terminology service it falls back to the store's
   `:valueset-lookup` operation, the name stores already provide it under."
  [req]
  (let [terminology (:fhir/terminology req)
        store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        params (or (:query-params req) {})]
    (if terminology
      (try
        {:status 200
         :body (terminology/lookup-code terminology params)}
        (catch Exception e
          {:status (or (:fhir/status (ex-data e)) 500)
           :body {:resourceType "OperationOutcome"
                  :issue [{:severity "error" :code "exception"
                           :diagnostics (ex-message e)}]}}))
      ;; Fallback to store operations
      (let [op-fn (:valueset-lookup (:operations store))]
        (if op-fn
          {:status 200 :body (op-fn store tenant-id params)}
          {:status 501
           :body {:resourceType "OperationOutcome"
                  :issue [{:severity "error" :code "not-supported"
                           :diagnostics "CodeSystem $lookup not supported"}]}})))))

(defn valueset-validate-code
  "Handler for ValueSet $validate-code: whether a code (`system` + `code`, or
   `url` naming the value set) is in a value set. Reads the query, folding in
   the instance id the way [[valueset-expand]] does.

   Without a terminology service it falls back to the store's
   `:valueset-validate-code` operation, then answers 501."
  [req]
  (let [terminology (:fhir/terminology req)
        store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        id (-> req :path-params :id)
        params (or (:query-params req) {})]
    (if terminology
      (try
        {:status 200
         :body (terminology/validate-code terminology
                 (cond-> params id (assoc :id id)))}
        (catch Exception e
          {:status (or (:fhir/status (ex-data e)) 500)
           :body {:resourceType "OperationOutcome"
                  :issue [{:severity "error" :code "exception"
                           :diagnostics (ex-message e)}]}}))
      (let [op-fn (:valueset-validate-code (:operations store))]
        (if op-fn
          {:status 200 :body (op-fn store tenant-id params id)}
          {:status 501
           :body {:resourceType "OperationOutcome"
                  :issue [{:severity "error" :code "not-supported"
                           :diagnostics "ValueSet $validate-code not supported"}]}})))))

(def ^:private bulk-export-resource-operations
  "Bulk Data IG per-resource $export operation declarations. Inferno's
   bulk_data operation_support check locates Patient- and Group-level export at
   rest.resource[type].operation, matching operation.name = \"export\" and the
   type's OperationDefinition canonical (system-level export is checked at the
   rest level instead). See BulkDataExportOperationTests#check_export_support."
  {"Patient" {:name "export"
              :definition "http://hl7.org/fhir/uv/bulkdata/OperationDefinition/patient-export"}
   "Group"   {:name "export"
              :definition "http://hl7.org/fhir/uv/bulkdata/OperationDefinition/group-export"}})

(defn- with-bulk-export-operations
  "Ensure the Patient and Group resource capabilities declare the Bulk Data
   $export operation. Patient is a registered resource type, so its existing
   entry is augmented in place; Group is not a registered type here, so a
   minimal resource entry is appended when absent."
  [resources]
  (let [present (into #{} (map :type) resources)
        augment (fn [entry]
                  (if-let [op (bulk-export-resource-operations (:type entry))]
                    (update entry :operation (fnil conj []) op)
                    entry))]
    (cond-> (mapv augment resources)
      (not (contains? present "Group"))
      (conj {:type "Group"
             :operation [(bulk-export-resource-operations "Group")]}))))

(defn- html-escape [s]
  (str/escape (str s) {\< "&lt;" \> "&gt;" \& "&amp;" \" "&quot;"}))

(defn capability-statement
  "The `metadata` handler. The publisher and software strings come from the
   host's `:fhir/capability-metadata`, `implementation.url` is the FHIR base the
   request reached, and `rest.security` carries the SMART `oauth-uris`
   extension built from the same `:fhir/smart-discovery` and
   `:fhir/oauth-base-url` the discovery document is."
  [schemas]
  (fn [req]
    (let [discovery  (sd/request-discovery req)
          oauth-base (sd/request-oauth-base req)
          {:keys [publisher software-name software-version implementation-description]}
          (sd/request-capability-metadata req)
          resources (mapv (fn [schema]
                            (let [props (m/properties schema)
                                  fhir-type (:resourceType props)
                                  cap-schema (:fhir/cap-schema props)
                                  interactions (:fhir/interactions props {})
                                  search-params (get-in interactions [:search-type :search-parameters] [])
                                  profiles (when cap-schema
                                             (->> (m/children cap-schema)
                                                  (map first)
                                                  (remove #{:default :malli.core/default})
                                                  (filterv string?)))]
                              (let [operations (:fhir/operations props {})
                                    has-update? (contains? interactions :update)
                                    has-create? (contains? interactions :create)
                                    has-delete? (contains? interactions :delete)]
                                (cond-> {:type fhir-type
                                         :interaction (let [valid-codes #{"read" "vread" "update" "patch" "delete"
                                                                           "history-instance" "history-type" "create" "search-type"}]
                                                        (into [] (comp (map name)
                                                                       (filter valid-codes)
                                                                       (map (fn [c] {:code c})))
                                                              (keys interactions)))}
                                  has-update? (assoc :updateCreate true
                                                     :conditionalUpdate true)
                                  has-create? (assoc :conditionalCreate true)
                                  has-delete? (assoc :conditionalDelete "single")
                                  (seq profiles)
                                  (assoc :supportedProfile profiles)
                                  (seq search-params)
                                  (assoc :searchParam (mapv (fn [sp]
                                                              {:name (:name sp)
                                                               :definition (or (:definition sp) (:url sp))
                                                               :type (:type sp)})
                                                            search-params))
                                  (seq operations)
                                  (assoc :operation (mapv (fn [[op-name op-config]]
                                                            {:name op-name
                                                             :definition (operation-definition-url
                                                                          fhir-type op-name op-config)})
                                                          operations))))))
                          schemas)]
      {:status 200
       :body {:resourceType "CapabilityStatement"
              ;; The bulk-data IG canonical advertises Bulk Data Access
              ;; ($export) support; Inferno's bulk_data suite asserts it is
              ;; present in `instantiates`.
              :instantiates ["http://hl7.org/fhir/us/core/CapabilityStatement/us-core-server"
                             "http://hl7.org/fhir/uv/bulkdata/CapabilityStatement/bulk-data"]
              :text {:status "generated"
                     :div (str "<div xmlns=\"http://www.w3.org/1999/xhtml\">"
                               (html-escape software-name) " Capability Statement</div>")}
              :status "active"
              :date (str (java.time.LocalDate/now))
              :publisher publisher
              :kind "instance"
              :software (cond-> {:name software-name}
                          software-version (assoc :version software-version))
              :implementation {:description implementation-description
                               :url (absolute-fhir-base req)}
              :fhirVersion "4.0.1"
              :format ["application/fhir+json"]
              :rest [{:mode "server"
                      :security {:cors true
                                 :service [{:coding [{:system "http://terminology.hl7.org/CodeSystem/restful-security-service"
                                                      :code "SMART-on-FHIR"}]}]
                                 :extension [(sd/oauth-uris-extension oauth-base discovery)]}
                      ;; System-level Bulk Data $export. Inferno's bulk_data
                      ;; operation_support check locates system export at the
                      ;; rest level (operation.name "export"); the patient- and
                      ;; group-level declarations live under their respective
                      ;; rest.resource entries (see with-bulk-export-operations).
                      :operation [{:name "export"
                                   :definition "http://hl7.org/fhir/uv/bulkdata/OperationDefinition/export"}]
                      :resource (with-bulk-export-operations resources)}]}})))

;; SMART Backend Services (bulk data) discovery advertised below only declares
;; what the token endpoint supports; the token issuance and `private_key_jwt`
;; RS384/ES384 client-assertion validation are entirely Ory Hydra's job. To
;; make a discovered backend-services flow actually work (Phase A of
;; docs/proposals/bulk-data-export-and-backend-services.md), the deployment
;; must, OUTSIDE dromon:
;;   1. Register an Ory Hydra client with
;;        grant_types:              ["client_credentials"]
;;        token_endpoint_auth_method: "private_key_jwt"
;;        jwks (or jwks_uri):        the PUBLIC half of the key the client
;;                                   (Inferno) signs its assertions with.
;;   2. Confirm Hydra accepts RS384/ES384 client assertions (must match the
;;      algs advertised here).
;;   3. Grant that client subject a Keto "system" read tuple so the resulting
;;      RS256 access token passes dromon's Keto authorization.
;; dromon's own token validation (Hydra RS256 access tokens) is unchanged.
(defn oauth-endpoint
  "`path` (starting with a slash) under the authorization server `base`, with
   exactly one slash between them. See `server.smart-discovery/oauth-endpoint`."
  [base path]
  (sd/oauth-endpoint base path))

(defn smart-configuration
  "Returns the SMART configuration handler (SMART App Launch 2.2.0).

   The authorization server's base URL is, in order: `oauth-base-url` when
   given; else the request's `:fhir/oauth-base-url`, which
   `server.router/default-middleware` injects from `resolve-options` (the
   host's `:oauth-base-url`, else `OAUTH_BASE_URL`, else
   `http://localhost:4444`); else `OAUTH_BASE_URL`, else
   `http://localhost:4444`, for a handler mounted outside that chain.

   The base is published verbatim as `issuer`, which a client compares with
   the `iss` of the tokens it receives, so it must be the issuer exactly,
   trailing slash included. The endpoints, capabilities and extra scopes come
   from the request's `:fhir/smart-discovery` (the `SMART_*` environment for a
   handler outside the chain); see `server.smart-discovery`."
  ([] (smart-configuration nil))
  ([oauth-base-url]
   (fn [req]
     (let [base (or oauth-base-url (sd/request-oauth-base req))]
       ;; Return a plain map body (no explicit Content-Type) so the muuntaja
       ;; response middleware serializes it, exactly like the /metadata
       ;; handler. Setting Content-Type here suppresses that encoding and Ring
       ;; then fails to stream the raw map (HTTP 500).
       {:status 200
        :body (sd/smart-configuration-body base (sd/request-discovery req))}))))

(defn- system-history-entry [base default-type res]
  (let [rt (or (:resourceType res) default-type)]
    (if (db/deleted-version? res)
      (history-entry base rt res)
      {:fullUrl (str base "/" rt "/" (:id res))
       :resource res
       :request {:method "PUT"
                 :url (str rt "/" (:id res))}
       :response {:status "200"}})))

(defn- system-history-versions
  "{:total n :versions [...]} for one page of the system history: from the
   store's `history-system-page` when it answers one, else by paging over each
   type's `history-type` in turn."
  [store tenant-id types params since skip limit]
  (or (db/paged-history-system store tenant-id (mapv keyword types)
                               {:since since :skip skip :count limit})
      (let [type-params (with-parsed-since params since)]
        (page-of (into []
                       (mapcat (fn [resource-type]
                                 (map #(cond-> % (nil? (:resourceType %))
                                         (assoc :resourceType (name resource-type)))
                                      (versions-since since (db/history-type store tenant-id
                                                                             (keyword resource-type)
                                                                             type-params)))))
                       types)
                 skip limit))))

(defn system-history
  "Handler for GET /_history, paged as `history-type` is."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        types (keys (:fhir/all-registries req))
        params (or (:query-params req) {})
        {:keys [limit skip since error] :as paging} (history-paging params)]
    (or error
        (let [{total :total results :versions}
              (system-history-versions store tenant-id types params since skip limit)]
          (history-bundle (str (fhir-base req) "/_history")
                          paging total
                          (narrative/present-entries
                           req :system-history
                           (mapv (partial system-history-entry (fhir-base req) nil) results)))))))

(defn system-search
  "Handler for GET|POST /_search — search across every resource type.

   A system-level search can only be expressed with parameters every type
   shares, so anything beyond the result parameters and the resource-level
   filters (`_id`, `_tag`, `_security`, `_profile`) is rejected rather than
   applied per type, where it would silently degrade to an unfiltered scan of
   the types that do not declare it."
  [req]
  (let [store (:fhir/store req)
        tenant-id (-> req :path-params :tenant-id)
        params (merge (or (:form-params req) {}) (or (:query-params req) {}))
        type-param (or (get params "_type") (get params :_type))
        all-registries (:fhir/all-registries req)
        unsupported (sr/unsupported-filter-params nil params)
        ;; If _type specified, search only those types; otherwise search all
        types (if type-param
                (str/split type-param #",")
                (keys all-registries))]
    (if (seq unsupported)
      (unsupported-params-response "system-level search" unsupported)
      (let [all-entries (mapcat
                          (fn [resource-type]
                            (let [registry (get all-registries resource-type)
                                  results (when registry
                                            (db/search store tenant-id (keyword resource-type)
                                                       (assoc params :_count 50 :_skip 0)
                                                       registry))]
                              (mapv (fn [res]
                                      {:fullUrl (str (fhir-base req) "/" resource-type "/" (:id res))
                                       :resource res
                                       :search {:mode "match"}})
                                    (or results []))))
                          types)]
        {:status 200
         :body {:resourceType "Bundle"
                :type "searchset"
                :total (count all-entries)
                :entry (narrative/present-entries req :system-search (vec all-entries))}}))))

(defn build-resource-decoders
  "Builds {resource-type-string -> decoder-fn} so a resource map can be
   coerced via the FHIR JSON transformer (extension promotion, java.time
   parsing, primitive extension renaming) using the resource's specific
   cap-schema. Used by both the transaction route (entries hold
   heterogeneous resource types and bypass reitit body coercion) and by
   the contained-resource decoder applied at the middleware level (the
   parent cap-schema treats `:contained` as a generic Resource map and
   does not dispatch the right per-type schema)."
  [schemas]
  (let [xf (fjt/fhir-json-transformer)]
    (into {}
          (keep (fn [schema]
                  (let [props (m/properties schema)
                        rt (:resourceType props)]
                    (when rt
                      [rt (m/decoder schema xf)]))))
          schemas)))

(defn build-resource-encoders
  "Builds {resource-type-string -> encoder-fn} for the response side: takes a
   stored resource map and runs the FHIR JSON transformer's encode direction
   to demote promoted extension fields back into the canonical `:extension`
   array. Mirrors `build-resource-decoders` and is used to recursively
   demote `:contained` resources on read."
  [schemas]
  (let [xf (fjt/fhir-json-transformer)]
    (into {}
          (keep (fn [schema]
                  (let [props (m/properties schema)
                        rt (:resourceType props)]
                    (when rt
                      [rt (m/encoder schema xf)]))))
          schemas)))


(defn coerce-resource-by-type
  "Decode a resource map (and its :contained children, recursively) using
   the matching cap-schema decoder from `decoders`. Falls back to the raw
   map when no decoder is registered for the resource type. Each contained
   child is dispatched independently by its own :resourceType."
  [decoders resource]
  (when resource
    (let [rt (:resourceType resource)
          decode (get decoders rt)
          decoded (if decode (try (decode resource) (catch Exception _ resource)) resource)]
      (cond-> decoded
        (seq (:contained decoded))
        (update :contained #(mapv (partial coerce-resource-by-type decoders) %))))))

(defn- decode-contained-only
  "Recursively decode just the :contained children of a resource. Used as
   a post-coercion middleware step on individual create/update routes
   where reitit has already decoded the parent via its cap-schema but the
   parent's `:contained [:sequential [:map …]]` schema does not dispatch
   per-type."
  [decoders resource]
  (if (and (map? resource) (seq (:contained resource)))
    (update resource :contained
            #(mapv (partial coerce-resource-by-type decoders) %))
    resource))

(defn encode-resource-by-type
  "Apply per-resourceType FHIR JSON encoding (demote-extensions, format
   java.time → ISO strings) to a single resource and any of its
   `:contained` children. Falls back to the raw map when no encoder is
   registered for the resource type."
  [encoders resource]
  (when resource
    (let [rt (:resourceType resource)
          encode (get encoders rt)
          encoded (if encode (try (encode resource) (catch Exception _ resource)) resource)]
      (cond-> encoded
        (seq (:contained encoded))
        (update :contained #(mapv (partial encode-resource-by-type encoders) %))))))

(defn- encode-contained-only
  "Recursively encode just the :contained children of a resource for
   responses. The parent itself is encoded by reitit's response coercion
   (or by the storage decoder for routes with no cap-schema response),
   but its `:contained` children are opaque to the parent's cap-schema
   and need per-type encoding here."
  [encoders resource]
  (if (and (map? resource) (seq (:contained resource)))
    (update resource :contained
            #(mapv (partial encode-resource-by-type encoders) %))
    resource))

(defn wrap-encode-contained-response
  "Middleware that recursively encodes (demotes) `:contained` resources in
   the response body. Wraps read/search/history handlers so the wire
   format always matches canonical FHIR JSON, regardless of whether the
   stored shape was promoted."
  [handler encoders]
  (fn [req]
    (let [resp (handler req)
          body (:body resp)]
      (cond
        ;; Search/history bundles: walk entries and encode their resources
        (and (map? body) (= "Bundle" (:resourceType body)) (seq (:entry body)))
        (update-in resp [:body :entry]
                   #(mapv (fn [entry]
                            (if (:resource entry)
                              (update entry :resource (partial encode-contained-only encoders))
                              entry))
                          %))

        (and (map? body) (:resourceType body))
        (update resp :body (partial encode-contained-only encoders))

        :else resp))))

(defn wrap-decode-contained
  "Middleware that recursively decodes `:contained` resources in the
   request body using per-resourceType cap-schema decoders. Runs after
   reitit's coerce-request-middleware so the parent body is already in
   its promoted/decoded form, but contained children (which the parent
   cap-schema treats as opaque Resource maps) still need per-type
   dispatching."
  [handler decoders]
  (fn [req]
    (let [resource-type (or (:fhir/resource-type req)
                            (get-in req [:parameters :body :resourceType]))
          ;; Capture the decoded request via a volatile and return a
          ;; constant from the trace body so Telemere's :run-val never
          ;; holds a ring request (which carries :reitit.core/match and
          ;; :fhir/store, both of which can OOM pr-str fallback).
          decoded (volatile! nil)
          _ (ftrace/trace!
              {:id :fhir/decode
               :data {:resource-type resource-type}}
              (do (vreset! decoded
                           (cond-> req
                             (and (get-in req [:parameters :body])
                                  (seq (get-in req [:parameters :body :contained])))
                             (update-in [:parameters :body] (partial decode-contained-only decoders))))
                  ::ok))]
      (handler @decoded))))

(defn- decode-bundle-entries
  "Walks Bundle entries and decodes each entry's :resource (if any) using
   the per-resourceType cap-schema decoder map. Emits a per-entry
   `:bundle/entry` telemere span scoped only to the decode work."
  [decoders raw-entries]
  (mapv
   (fn [idx entry]
     (let [req-map (:request entry)
           method (some-> (:method req-map) str/upper-case)
           url (:url req-map)
           parts (when url (str/split url #"/"))
           entry-rt (first parts)
           entry-id (second parts)]
       (ftrace/trace!
        {:id :bundle/entry
         :data {:index idx
                :method method
                :resource-type entry-rt
                :id entry-id}}
        (if (:resource entry)
          (update entry :resource
                  #(coerce-resource-by-type decoders %))
          entry))))
   (range)
   raw-entries))

;; ---------------------------------------------------------------------------
;; PATCH inside a Bundle
;;
;; No store executes a PATCH entry: their Bundle paths build tx data per
;; method and none has a PATCH arm. Rather than push a patch engine into
;; every backend, a PATCH entry is resolved here into the guarded PUT that
;; performs it — read the current resource, apply the operations, write the
;; result back under a precondition anchored to the version just read. The
;; anchor is what keeps the read-modify-write atomic: a writer who commits
;; in between fails the compare-and-set instead of being clobbered.
;; ---------------------------------------------------------------------------

(def ^:private json-patch-media-type "application/json-patch+json")

(def ^:private patch-document-mapper
  "Decodes a patch document the way the router decodes an
   `application/json-patch+json` body (`server.router/java-time-decode-mapper`,
   which this namespace cannot require): keyword keys, and decimals as
   BigDecimal so a FHIR decimal keeps its scale."
  (json/object-mapper {:decode-key-fn keyword :bigdecimals true}))

(defn- decode-patch-document
  "The JSON Patch operations a Bundle PATCH entry carries.

   FHIR's way of putting a patch document in a Bundle is a Binary whose
   contentType is the patch media type and whose `data` is the base64 body;
   that is what jib3's session transport sends. A bare operations array is
   accepted too, since a client holding the ops has nowhere else to put
   them. Returns nil for anything else, which the caller refuses."
  [resource]
  (cond
    (sequential? resource)
    (vec resource)

    (and (map? resource)
         (= "Binary" (:resourceType resource))
         (= json-patch-media-type (:contentType resource))
         (string? (:data resource)))
    (try
      (let [decoded (String. (.decode (java.util.Base64/getDecoder)
                                      ^String (:data resource))
                             java.nio.charset.StandardCharsets/UTF_8)
            ops (json/read-value decoded patch-document-mapper)]
        (when (sequential? ops) (vec ops)))
      (catch Exception _ nil))

    :else nil))

(defn- patch-entry? [entry]
  (= "PATCH" (some-> (get-in entry [:request :method]) str/upper-case)))

(defn- resolve-patch-entry
  "Rewrite a PATCH entry into the guarded PUT that performs it. Throws an
   ex-info carrying :fhir/status for a patch this server cannot execute —
   never returns the entry unchanged, because an unexecuted PATCH handed to
   a store comes back as a 200 over an untouched resource."
  [store tenant-id entry]
  (let [request (:request entry)
        url (or (:url request) "")
        [type id] (str/split url #"/")
        ops (decode-patch-document (:resource entry))]
    (cond
      (str/starts-with? url "urn:")
      (throw (ex-info (str "PATCH cannot target a bundle-local reference: " url)
                      {:fhir/status 422 :fhir/code "not-supported"}))

      (or (str/blank? (str type)) (str/blank? (str id)))
      (throw (ex-info (str "PATCH entry needs a Type/id url, got: " (pr-str url))
                      {:fhir/status 400 :fhir/code "invalid"}))

      (nil? ops)
      (throw (ex-info (str "PATCH entry carries no readable " json-patch-media-type
                           " document")
                      {:fhir/status 400 :fhir/code "invalid"}))

      :else
      (let [existing (db/read-resource store tenant-id (keyword type) id)]
        (when (nil? existing)
          (throw (ex-info (str type "/" id " not found")
                          {:fhir/status 404 :fhir/code "not-found"})))
        (let [patched (json-patch/apply-patch existing ops)
              version (get-in existing [:meta :versionId])]
          (assoc entry
                 :resource patched
                 ;; A guard the client sent wins over the anchor: theirs is
                 ;; the stricter claim, and replacing it with the version we
                 ;; just read would answer a precondition they never made.
                 :request (cond-> (assoc request :method "PUT")
                            (and version (nil? (:ifMatch request)))
                            (assoc :ifMatch (str "W/\"" version "\"")))))))))

(defn- resolve-patch-entries
  "Every PATCH entry resolved into a guarded PUT. Any refusal throws, which
   is the atomic answer a transaction Bundle wants: one entry the server
   cannot execute fails the whole Bundle."
  [store tenant-id entries]
  (mapv (fn [entry]
          (if (patch-entry? entry)
            (resolve-patch-entry store tenant-id entry)
            entry))
        entries))

(defn- entry-error-response
  "A batch entry's own error response, built from a resolution failure."
  [e]
  (let [{:fhir/keys [status code]} (ex-data e)
        status (or status 400)]
    {:response {:status (str status " " (case (long status)
                                          400 "Bad Request"
                                          404 "Not Found"
                                          409 "Conflict"
                                          412 "Precondition Failed"
                                          422 "Unprocessable Entity"
                                          "Error"))
                :outcome {:resourceType "OperationOutcome"
                          :issue [{:severity "error"
                                   :code (or code "processing")
                                   :diagnostics (ex-message e)}]}}}))

(defn- entries-guarded?
  "Whether any entry asked for a precondition. Which entry's write lost a
   race is not recoverable from a whole-Bundle failure, so the guard the
   caller supplied is what decides whether that failure is named a
   precondition failure (412) or a plain concurrent-write conflict (409)."
  [entries]
  (boolean (some #(or (get-in % [:request :ifMatch])
                      (get-in % [:request "ifMatch"]))
                 entries)))

(defn- outcome-failure-status
  "The HTTP status for an OperationOutcome a store RETURNED in place of a
   response Bundle. Backends are contracted to throw instead, so this is the
   backstop for one that does not: answering 200 would hand the client a
   refusal under a success status line."
  [outcome guarded?]
  (let [codes (set (map :code (:issue outcome)))]
    (cond
      (contains? codes "conflict") (if guarded? 412 409)
      (seq codes) 500)))

(defn- bundle-response
  "The store's Bundle under a 200, unless it handed back an OperationOutcome
   instead — see outcome-failure-status."
  [res entries]
  (if-let [status (and (= "OperationOutcome" (:resourceType res))
                       (outcome-failure-status res (entries-guarded? entries)))]
    {:status status :body res}
    {:status 200 :body res}))

(defn transaction [decoders]
  (fn [req]
    (let [store (:fhir/store req)
          tenant-id (-> req :path-params :tenant-id)
          body (:body-params req)
          resource-type (:resourceType body)
          bundle-type (:type body)
          raw-entries (:entry body)]
      (if (and (= resource-type "Bundle") (#{"transaction" "batch"} bundle-type))
        (if (= bundle-type "transaction")
          ;; Transaction: atomic — all succeed or all fail. Store failures
          ;; carry a :fhir/status that wrap-fhir-exceptions turns into the
          ;; right response, so they are deliberately NOT caught here: a
          ;; blanket catch flattened every one of them — a failed
          ;; precondition included — into the same 400.
          (let [entries (ftrace/trace!
                         {:id :bundle/transaction
                          :data {:tenant-id tenant-id
                                 :entry-count (count raw-entries)}}
                         (decode-bundle-entries decoders raw-entries))
                ;; ORDERING PIN: the narrative pass runs AFTER
                ;; `resolve-patch-entries`, never before. That rewrite turns a
                ;; PATCH entry into a guarded PUT, so deriving from the
                ;; pre-patch body would persist prose describing the resource
                ;; as it used to be — silently, with no failed write.
                entries (narrative/ensure-bundle-narrative
                         (:fhir/narrative req)
                         (resolve-patch-entries store tenant-id entries))]
            (bundle-response
             (narrative/present-bundle-response
              req :transaction
              (transact-transaction! req store tenant-id entries))
             entries))
          ;; Batch: each entry independent. Decode entries (with per-entry
          ;; spans), then hand off to the store's batch impl which emits
          ;; :store/transact-bundle around its work. A PATCH this server
          ;; cannot resolve becomes that entry's own error response rather
          ;; than failing its siblings.
          ;; Batch, not just transaction: same handler, same client-visible
          ;; write, so it gets the same narrative pass, on resolved entries.
          (let [decoded (decode-bundle-entries decoders raw-entries)
                resolved (mapv (fn [entry]
                                 (if (patch-entry? entry)
                                   (try {:entry (resolve-patch-entry store tenant-id entry)}
                                        (catch Exception e {:error (entry-error-response e)}))
                                   {:entry entry}))
                               decoded)
                res (transact-bundle! req store tenant-id
                                        (narrative/ensure-bundle-narrative
                                         (:fhir/narrative req)
                                         (into [] (keep :entry) resolved)))
                ;; Weave the store's responses back into input order around
                ;; the entries it never saw.
                from-store (volatile! (seq (:entry res)))
                woven (mapv (fn [{:keys [error]}]
                              (or error
                                  (let [[head & tail] @from-store]
                                    (vreset! from-store tail)
                                    head)))
                            resolved)]
            (bundle-response
             (narrative/present-bundle-response req :batch (assoc res :entry woven))
             decoded)))
        {:status 400
         :body {:resourceType "OperationOutcome"
                :issue [{:severity "error"
                         :code "invalid"
                         :diagnostics "Expected a Bundle of type transaction or batch"}]}}))))
