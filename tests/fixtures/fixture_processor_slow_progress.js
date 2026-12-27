/**
 * A processor file to be used in tests.
 *
 * The job named "slow" reports progress and then stays busy for a while.
 */
'use strict';

const delay = require('./delay');

module.exports = async function (job) {
  if (job.name === 'slow') {
    await job.updateProgress(10);
    await delay(2000);
  }
  return job.name;
};
