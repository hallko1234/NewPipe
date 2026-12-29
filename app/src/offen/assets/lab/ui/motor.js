// Verbindung zur App ("Motor"): Befehle hinschicken, Antwort als Promise zurück.
const Motor = (() => {
  let counter = 0;
  const waiting = {};
  window.__motorAnswer = (id, ok, data) => {
    const w = waiting[id];
    if (!w) return;
    delete waiting[id];
    if (ok) w.resolve(data); else w.reject(new Error(String(data)));
  };
  function call(command, args) {
    return new Promise((resolve, reject) => {
      const id = 'c' + (++counter);
      waiting[id] = { resolve, reject };
      try {
        window.MotorNative.call(id, command, JSON.stringify(args || {}));
      } catch (e) {
        delete waiting[id];
        reject(e);
      }
    });
  }
  return { call };
})();
