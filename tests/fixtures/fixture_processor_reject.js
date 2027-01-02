'use strict';

module.exports = job => Promise.reject(job.data.reason);
