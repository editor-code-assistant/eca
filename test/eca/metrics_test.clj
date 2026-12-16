(ns eca.metrics-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [eca.logger :as logger]
   [eca.metrics :as metrics]))

(set! *warn-on-reflection* true)

(deftest task-logging-test
  (let [logs* (atom [])
        counts* (atom [])
        m (reify metrics/IMetrics
            (start! [_])
            (count! [_ metric value _] (swap! counts* conj [metric value])))]
    (with-redefs [logger/info #(swap! logs* conj [:info %])
                  logger/debug #(swap! logs* conj [:debug %])
                  metrics/start-time->end-time-ms (constantly "2ms")]
      (testing "the caller chooses the level, not the task ID"
        (with-redefs [logger/debug-enabled? (constantly true)]
          (is (= :ok (metrics/task m :test/work :ok)))
          (is (= :done (metrics/debug-task m :test/work :done)))
          (is (= [[:info "[TEST] work 2ms"] [:debug "[TEST] work 2ms"]] @logs*))))
      (testing "disabled debug logging skips formatting, not the body or counter"
        (reset! logs* [])
        (with-redefs [logger/debug-enabled? (constantly false)
                      metrics/start-time->end-time-ms (fn [_] (is false "Unexpected formatting"))]
          (is (= 42 (metrics/debug-task m :test/work 42)))
          (is (empty? @logs*))))
      (testing "a failed body still throws without counting a completed task"
        (is (thrown? IllegalStateException (metrics/debug-task m :test/work (throw (IllegalStateException.))))))
      (is (= (repeat 3 ["task-work" 1]) @counts*)))))
