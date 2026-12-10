(ns eca.features.chat.loop-guard
  "Detects a model stuck repeating itself: the end of its output is one
   block repeated back to back.")

(set! *warn-on-reflection* true)

(def ^:private gram
  "Length of the tail searched backwards to find candidate periods."
  16)

(def ^:private min-period
  "Shortest block length checked."
  16)

(def ^:private max-period
  "Longest block length checked."
  1024)

(def ^:private min-copies
  "Copies of the block, back to back, needed at the end."
  4)

(def ^:private min-length
  "Shortest repeated tail, and shortest text, checked. High enough that
   repetitive content a model drafts while thinking, like a sprite of zeros
   or a tile map with identical rows, doesn't count; a real loop goes on
   forever, so waiting for 8000 chars only costs a few seconds."
  8000)

(def ^:private window
  "The longest tail of the text that a check reads."
  (max min-length (* min-copies max-period)))

(defn repeating-tail
  "Returns `{:period p}` when the end of `s` is one block of `p` chars
   repeated back to back, at least `min-copies` times and over at least
   `min-length` chars; else nil.

   Only exact back-to-back repetition at the end is detected: it has
   essentially no false positives on healthy output, unlike loose n-gram
   counting. A model going in paraphrased circles is not caught."
  [^String s]
  (let [len (count s)]
    (when (>= len min-length)
      (let [n (min len window)
            s (subs s (- len n))
            end (- n gram)
            g (subs s end)]
        (loop [from (- end min-period)]
          (let [idx (.lastIndexOf s g (int from))
                p (- end idx)
                l (max min-length (* min-copies p))
                start (- n l)]
            (when (and (>= idx 0) (<= p max-period))
              (if (and (<= l n)
                       (.regionMatches s (int start) s (int (+ start p)) (int (- l p))))
                {:period p}
                (recur (dec idx))))))))))
