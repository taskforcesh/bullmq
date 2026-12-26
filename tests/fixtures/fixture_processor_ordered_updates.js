'use strict';

module.exports = async job => {
  for (let i = 0; i < 100; i++) {
    await job.updateProgress(i);
    await job.log(String(i));
    await job.updateData({ i });
  }
  return 99;
};
