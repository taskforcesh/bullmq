/**
 * A processor file to be used in tests.
 *
 */
'use strict';

module.exports = async function (job) {
  if (job.data.outOfMemory) {
    const chunks = [];
    for (;;) {
      chunks.push(new Array(1e5).fill(Math.random()));
    }
  }

  return 42;
};
