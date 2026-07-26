(ns relay
  "The nREPL relay that puts a browser tab within reach of a bb task.

     bb task --(nrepl client)--> relay :3339 --(websocket :3340)--> Epupp
     --> Scittle REPL in the book reader tab

   Ports default to 3339/3340, matching `download-book`'s default `--port`, so
   the relay and the downloader agree without being told."
  (:require [sci.nrepl.browser-server :as bp]))

(defn browser-nrepl
  "Start the relay and block. Connect Epupp's popup to the websocket port, and
   point editors or `bb download-book` at the nREPL port."
  [{:keys [nrepl-port websocket-port]
    :or {nrepl-port 3339 websocket-port 3340}}]
  (bp/start! {:nrepl-port nrepl-port :websocket-port websocket-port})
  (println (format "Relay up: nREPL %d, websocket %d. Connect Epupp, then run `bb download-book`."
                   nrepl-port websocket-port))
  (deref (promise)))

(comment
  (browser-nrepl {:nrepl-port 3339 :websocket-port 3340})
  :rcf)
