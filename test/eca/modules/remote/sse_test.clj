(ns eca.modules.remote.sse-test
  (:require
   [clojure.core.async :as async]
   [clojure.test :refer [deftest is testing]]
   [eca.modules.remote.sse :as m.remote.sse])
  (:import
   [java.io ByteArrayOutputStream OutputStream]))

(deftest create-connections-test
  (testing "creates an atom with empty set"
    (let [conns (m.remote.sse/create-connections)]
      (is (instance? clojure.lang.Atom conns))
      (is (= #{} @conns)))))

(deftest add-and-remove-client-test
  (testing "add-client! adds to connections, remove-client! removes"
    (let [conns (m.remote.sse/create-connections)
          os (ByteArrayOutputStream.)
          client (m.remote.sse/add-client! conns os)]
      (is (= 1 (count @conns)))
      (is (contains? @conns client))
      (m.remote.sse/remove-client! conns client)
      (is (= 0 (count @conns))))))

(deftest broadcast-test
  (testing "broadcast! writes SSE-formatted event to client"
    (let [conns (m.remote.sse/create-connections)
          os (ByteArrayOutputStream.)
          client (m.remote.sse/add-client! conns os)]
      (m.remote.sse/broadcast! conns "chat:status-changed" {:chatId "abc" :status "running"})
      ;; Give writer loop time to process
      (Thread/sleep 100)
      (let [output (.toString os "UTF-8")]
        (is (.contains output "event: chat:status-changed"))
        (is (.contains output "data: ")))
      (m.remote.sse/remove-client! conns client))))

(deftest broadcast-backpressure-test
  (testing "dropping buffer prevents blocking when client is slow"
    (let [conns (m.remote.sse/create-connections)
          os (ByteArrayOutputStream.)
          client (m.remote.sse/add-client! conns os)]
      ;; Flood the channel — should not block
      (dotimes [i 500]
        (m.remote.sse/broadcast! conns "test:event" {:i i}))
      ;; Should still be connected (no exception)
      (is (= 1 (count @conns)))
      (m.remote.sse/remove-client! conns client))))

(deftest close-all-test
  (testing "close-all! removes all clients"
    (let [conns (m.remote.sse/create-connections)
          os1 (ByteArrayOutputStream.)
          os2 (ByteArrayOutputStream.)]
      (m.remote.sse/add-client! conns os1)
      (m.remote.sse/add-client! conns os2)
      (is (= 2 (count @conns)))
      (m.remote.sse/close-all! conns)
      (is (= 0 (count @conns))))))

(defn- recording-stream
  "An output stream recording what it is written and by which threads; it
   throws `fail` (when given) on every write."
  ([] (recording-stream nil))
  ([fail]
   (let [out (ByteArrayOutputStream.)
         threads* (atom #{})
         os (proxy [OutputStream] []
              (write
                ([b]
                 (swap! threads* conj (Thread/currentThread))
                 (when fail (throw fail))
                 (if (int? b) (.write out (int b)) (.write out ^bytes b)))
                ([b off len]
                 (swap! threads* conj (Thread/currentThread))
                 (when fail (throw fail))
                 (.write out ^bytes b (int off) (int len))))
              (flush []))]
     {:os os :out out :threads* threads*})))

(defn- eventually [pred]
  (loop [n 0]
    (cond (pred) true
          (< n 100) (do (Thread/sleep 20) (recur (inc n)))
          :else false)))

(deftest heartbeat-test
  (testing "a quiet stream gets SSE comment lines, so it stays alive"
    (let [conns (m.remote.sse/create-connections)
          {:keys [os out]} (recording-stream)
          client (m.remote.sse/add-client! conns os)
          stop-ch (m.remote.sse/start-heartbeat! conns 20)]
      (is (eventually #(.contains (.toString ^ByteArrayOutputStream out "UTF-8") ":\n\n")))
      (async/close! stop-ch)
      (m.remote.sse/remove-client! conns client)))
  (testing "only the client's writer loop writes its stream, as Jetty rejects concurrent writes"
    (let [conns (m.remote.sse/create-connections)
          {:keys [os out threads*]} (recording-stream)
          client (m.remote.sse/add-client! conns os)
          stop-ch (m.remote.sse/start-heartbeat! conns 1)]
      (dotimes [i 200]
        (m.remote.sse/broadcast! conns "test:event" {:i i}))
      (is (eventually #(.contains (.toString ^ByteArrayOutputStream out "UTF-8") ":\n\n")))
      (async/close! stop-ch)
      (is (= 1 (count @threads*)))
      (m.remote.sse/remove-client! conns client)))
  (testing "a write failing with any exception drops that client only; the others keep their heartbeats"
    (let [conns (m.remote.sse/create-connections)
          failing (recording-stream (IllegalStateException. "s=OPEN,api=BLOCKED,sc=false,e=null"))
          healthy (recording-stream)
          done-ch (async/chan)
          _ (m.remote.sse/add-client! conns (:os failing) done-ch)
          client (m.remote.sse/add-client! conns (:os healthy))
          stop-ch (m.remote.sse/start-heartbeat! conns 20)]
      (is (= :closed (async/alt!! done-ch :closed (async/timeout 2000) :timeout))
          "its stream ends, so the client reconnects")
      (is (= #{client} @conns))
      (let [written #(count (.toString ^ByteArrayOutputStream (:out healthy) "UTF-8"))
            before (written)]
        (is (eventually #(> (written) before))))
      (async/close! stop-ch)
      (m.remote.sse/remove-client! conns client))))
