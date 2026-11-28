/**
 * A processor file with a slow synchronous module initialization, used to test
 * worker force-close while children are still initializing.
 */
'use strict';

const delay = require('./delay');

const waitUntil = Date.now() + 1000;
while (Date.now() < waitUntil) {
  // Simulate a heavy module load (e.g. ML models or native bindings)
}

module.exports = function () {
  return delay(50).then(() => 42);
};
