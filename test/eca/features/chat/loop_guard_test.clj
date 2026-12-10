(ns eca.features.chat.loop-guard-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.features.chat.loop-guard :as f.chat.loop-guard]))

(defn ^:private block
  "A block of exactly `n` chars, with no repetition inside."
  [n]
  (subs (apply str (map #(str "step " % " of the plan; ") (range 500))) 0 n))

(defn ^:private prose [n]
  (subs (apply str (map #(str "Line " % ": looking at a different part of the code.\n") (range 1000))) 0 n))

(defn ^:private rows
  "`n` identical lines of `row`."
  [n row]
  (apply str (repeat n (str row "\n"))))

(deftest repeating-tail-test
  (testing "normal prose isn't a loop"
    (is (nil? (f.chat.loop-guard/repeating-tail
               (string/join "\n" (map #(str "Line " % ": checking another thing here.") (range 300)))))))

  (testing "a 388-char block repeated over 8000 chars after some text is a loop"
    (let [b (block 388)]
      (is (= {:period 388}
             (f.chat.loop-guard/repeating-tail (apply str (prose 200) (repeat 21 b)))))))

  (testing "a block repeated over less than 8000 chars isn't a loop yet"
    (let [b (block 388)]
      (is (nil? (f.chat.loop-guard/repeating-tail (apply str (prose 200) (repeat 15 b)))))))

  (testing "repetitive content drafted while thinking isn't a loop"
    (is (nil? (f.chat.loop-guard/repeating-tail
               (str "const sprite = [\n" (rows 64 (str "  " (apply str (repeat 32 "0,"))))))))
    (is (nil? (f.chat.loop-guard/repeating-tail
               (str "Level layout:\n" (rows 100 (apply str (repeat 40 "W")))))))
    (is (nil? (f.chat.loop-guard/repeating-tail
               (rows 150 "  {:name \"item\" :qty 1 :price 10.0}")))))

  (testing "a short-period loop is found at a multiple of its period"
    (let [result (f.chat.loop-guard/repeating-tail (apply str (repeat 2100 "the ")))]
      (is (some? result))
      (is (zero? (mod (:period result) 4)))
      (is (>= (:period result) 16))))

  (testing "an endless separator or whitespace run is a loop too"
    (is (= {:period 16} (f.chat.loop-guard/repeating-tail (apply str (repeat 9000 "-")))))
    (is (= {:period 16} (f.chat.loop-guard/repeating-tail (apply str (repeat 2500 "\n \t "))))))

  (testing "a loop followed by different text isn't at the end"
    (let [b (block 388)]
      (is (nil? (f.chat.loop-guard/repeating-tail (apply str (concat (repeat 25 b) [(prose 300)])))))))

  (testing "blocks longer than the max period aren't checked"
    (let [b (block 1100)]
      (is (nil? (f.chat.loop-guard/repeating-tail (apply str (repeat 8 b)))))))

  (testing "short strings aren't checked"
    (is (nil? (f.chat.loop-guard/repeating-tail (apply str (repeat 24 "Writing...\n")))))
    (is (nil? (f.chat.loop-guard/repeating-tail "")))))
