## [3.8.8](https://github.com/taskforcesh/bullmq/compare/vpy3.8.7...vpy3.8.8) (2027-01-02)

### Bug Fixes

* **job:** check lists with the right script when LPOS is not available [python] ([#5550](https://github.com/taskforcesh/bullmq/issues/5550)) ([416379d](https://github.com/taskforcesh/bullmq/commit/416379d2736bef8766a46254e851c1fdab335154))

## [3.8.6](https://github.com/taskforcesh/bullmq/compare/vpy3.8.5...vpy3.8.6) (2026-12-30)

### Bug Fixes

* **worker:** keep renewing locks during graceful shutdown [python] ([#5468](https://github.com/taskforcesh/bullmq/issues/5468)) ([93d3e24](https://github.com/taskforcesh/bullmq/commit/93d3e2407d757baed9ee781265e66a4eb1c2b5e9)), closes [#5456](https://github.com/taskforcesh/bullmq/issues/5456)

## [3.8.5](https://github.com/taskforcesh/bullmq/compare/vpy3.8.4...vpy3.8.5) (2026-12-30)

### Bug Fixes

* **queue:** keep priority when promoting or retrying jobs in bulk (python) (php) (rust) (dotnet) (golang) ([#5057](https://github.com/taskforcesh/bullmq/issues/5057)) ([4586d4d](https://github.com/taskforcesh/bullmq/commit/4586d4d20ec57d4398c000e4d79c0275f7a80435)), closes [#5056](https://github.com/taskforcesh/bullmq/issues/5056)

## [3.8.4](https://github.com/taskforcesh/bullmq/compare/vpy3.8.3...vpy3.8.4) (2026-12-26)

### Bug Fixes

* **deps:** update security patches [python] [security] [python] ([#5376](https://github.com/taskforcesh/bullmq/issues/5376)) ([c5943e6](https://github.com/taskforcesh/bullmq/commit/c5943e6c172fc053f405878ae555c7707e13f6fa))

## [3.8.3](https://github.com/taskforcesh/bullmq/compare/vpy3.8.2...vpy3.8.3) (2026-12-26)

### Bug Fixes

* **deps:** update dependency croniter to v8 [security] [python] ([#5382](https://github.com/taskforcesh/bullmq/issues/5382)) ([3188e24](https://github.com/taskforcesh/bullmq/commit/3188e24daa7a1ef5ec804540571fa27ae4878b70))

## [3.8.2](https://github.com/taskforcesh/bullmq/compare/vpy3.8.1...vpy3.8.2) (2026-12-26)

### Bug Fixes

* **worker:** expose the stored finish time in completed events [python] ([#5416](https://github.com/taskforcesh/bullmq/issues/5416)) ([03ac567](https://github.com/taskforcesh/bullmq/commit/03ac5675b11084bea8a6a9f9a242dea138108fa6))

## [3.8.1](https://github.com/taskforcesh/bullmq/compare/vpy3.8.0...vpy3.8.1) (2026-12-25)

### Bug Fixes

* **worker:** never block for less than 2ms [python] [elixir] [rust] [golang] ([#5423](https://github.com/taskforcesh/bullmq/issues/5423)) ref [#3516](https://github.com/taskforcesh/bullmq/issues/3516) ([25cecd9](https://github.com/taskforcesh/bullmq/commit/25cecd9922af15710f064361af69d2ba72b74ae8))

# [3.8.0](https://github.com/taskforcesh/bullmq/compare/vpy3.7.2...vpy3.8.0) (2026-12-22)


### Features

* **queue:** add count and missing state count getters [python] ([#5357](https://github.com/taskforcesh/bullmq/issues/5357)) fixes [#5356](https://github.com/taskforcesh/bullmq/issues/5356) ([7e537c5](https://github.com/taskforcesh/bullmq/commit/7e537c52116ca4af7e3d95dce8ef627401e04bd2))

## [3.7.2](https://github.com/taskforcesh/bullmq/compare/vpy3.7.1...vpy3.7.2) (2026-12-19)


### Bug Fixes

* **worker:** keep lock renewal for re-run when earlier run finishes (python) (elixir) ([#5296](https://github.com/taskforcesh/bullmq/issues/5296)) ([6d828cc](https://github.com/taskforcesh/bullmq/commit/6d828cc1a6c0cda4776ebdf7741d5b15f4bb0dbf))

## [3.7.1](https://github.com/taskforcesh/bullmq/compare/vpy3.7.0...vpy3.7.1) (2026-12-16)


### Bug Fixes

* **rate-limit:** use global duration over worker limiter (python) (elixir) (rust) (dotnet) (golang) ([#5330](https://github.com/taskforcesh/bullmq/issues/5330)) ([d4d5367](https://github.com/taskforcesh/bullmq/commit/d4d536705f40f6d7da6b83e1cebd3d00c8174c6f))

# [3.7.0](https://github.com/taskforcesh/bullmq/compare/vpy3.6.4...vpy3.7.0) (2026-11-26)


### Features

* **python:** add FlowProducer.getFlow, getIgnoredChildrenFailures and RateLimitError [python] ([#5209](https://github.com/taskforcesh/bullmq/issues/5209)) ([12327b2](https://github.com/taskforcesh/bullmq/commit/12327b22d1f8746e521a354c79d2ec9208495772))

## [3.6.4](https://github.com/taskforcesh/bullmq/compare/vpy3.6.3...vpy3.6.4) (2026-11-24)


### Bug Fixes

* **postgres:** validate the lock token in move_active_to_wait (python) (elixir) (dotnet) ([#5215](https://github.com/taskforcesh/bullmq/issues/5215)) ([c105166](https://github.com/taskforcesh/bullmq/commit/c105166858ca2244d18130229befb920d1704927))

## [3.6.3](https://github.com/taskforcesh/bullmq/compare/vpy3.6.2...vpy3.6.3) (2026-11-19)


### Bug Fixes

* **postgres:** don't report a claimable job while the queue is maxed (python)(elixir)(dotnet) ([#5163](https://github.com/taskforcesh/bullmq/issues/5163)) ([42745d5](https://github.com/taskforcesh/bullmq/commit/42745d5e29fae50bf5f255bf2285cde903c2497a))

## [3.6.2](https://github.com/taskforcesh/bullmq/compare/vpy3.6.1...vpy3.6.2) (2026-11-17)


### Bug Fixes

* **worker:** stop spinning on a canceled helper task in close() and pause() [python] ([#5054](https://github.com/taskforcesh/bullmq/issues/5054)) fixes [#5053](https://github.com/taskforcesh/bullmq/issues/5053) ([9ea047f](https://github.com/taskforcesh/bullmq/commit/9ea047fd43cc530eef73a04ccab0d8519f20cbb9))

## [3.6.1](https://github.com/taskforcesh/bullmq/compare/vpy3.6.0...vpy3.6.1) (2026-11-12)


### Bug Fixes

* **flow:** remove deduplication key that is associated with parent job that is removed (python) (elixir) (php) (rust) (dotnet) ([#5078](https://github.com/taskforcesh/bullmq/issues/5078)) ([2353552](https://github.com/taskforcesh/bullmq/commit/2353552f1e9f55db2bdfa5bdcf604e2cead7972a))

# [3.6.0](https://github.com/taskforcesh/bullmq/compare/vpy3.5.0...vpy3.6.0) (2026-11-11)


### Bug Fixes

* **deps:** upgrade redis to v8.1.0 and msgpack to v1.2.4 [python] ([#4921](https://github.com/taskforcesh/bullmq/issues/4921)) ([5970020](https://github.com/taskforcesh/bullmq/commit/5970020a858601585e58ac603516f48e0313fa06))


### Features

* **queue:** support getMetrics method [python] ([#5024](https://github.com/taskforcesh/bullmq/issues/5024)) ([2c630c4](https://github.com/taskforcesh/bullmq/commit/2c630c4a95b41a65a5ed01271b66df47a8881c01))

# [3.5.0](https://github.com/taskforcesh/bullmq/compare/vpy3.4.6...vpy3.5.0) (2026-11-04)


### Features

* **deduplication:** support schedule option (python) (elixir) (php) (rust) (dotnet) ([#5048](https://github.com/taskforcesh/bullmq/issues/5048)) ([31b151d](https://github.com/taskforcesh/bullmq/commit/31b151d3236183e3707f178a1b4c79b83f607bdf))


### Performance Improvements

* **worker:** fetch next job when moving a job to completed [python] ([#5050](https://github.com/taskforcesh/bullmq/issues/5050)) ([04be3aa](https://github.com/taskforcesh/bullmq/commit/04be3aaf2e6dfb1664d14a7f4efb19fe0b31b6b9))

## [3.4.6](https://github.com/taskforcesh/bullmq/compare/vpy3.4.5...vpy3.4.6) (2026-10-28)


### Bug Fixes

* **flow:** defer parent release until all children are added (python) (elixir) (rust) (dotnet) ([#4988](https://github.com/taskforcesh/bullmq/issues/4988)) fixes [#4944](https://github.com/taskforcesh/bullmq/issues/4944) ([0e1a990](https://github.com/taskforcesh/bullmq/commit/0e1a990ebcb704c3a8e1b9dae564665ba6487219))

## [3.4.5](https://github.com/taskforcesh/bullmq/compare/vpy3.4.4...vpy3.4.5) (2026-10-27)


### Bug Fixes

* **worker:** keep blocking connection socket timeout above block timeout [python] ([#4990](https://github.com/taskforcesh/bullmq/issues/4990)) ([d4e749e](https://github.com/taskforcesh/bullmq/commit/d4e749e7b47b510e6677bc25dfeaef9048e0299f))

## [3.4.4](https://github.com/taskforcesh/bullmq/compare/vpy3.4.3...vpy3.4.4) (2026-10-27)


### Bug Fixes

* **job:** make changePriority work and read priority from the job hash [python] ([#5022](https://github.com/taskforcesh/bullmq/issues/5022)) ([6dc4745](https://github.com/taskforcesh/bullmq/commit/6dc4745f1121e68dcbc77d5e59fb88d1b17cb5af))

## [3.4.3](https://github.com/taskforcesh/bullmq/compare/vpy3.4.2...vpy3.4.3) (2026-10-20)


### Performance Improvements

* **deduplication:** use LPOS for keepLastIfActive membership check (python)(elixir)(php)(rust) ([#4956](https://github.com/taskforcesh/bullmq/issues/4956)) ([8796b66](https://github.com/taskforcesh/bullmq/commit/8796b66653baa58b8ecf261d7d7595cc8b72e020)), closes [#4613](https://github.com/taskforcesh/bullmq/issues/4613)

## [3.4.2](https://github.com/taskforcesh/bullmq/compare/vpy3.4.1...vpy3.4.2) (2026-10-19)


### Bug Fixes

* **job-scheduler:** read the seconds field first in 6-field cron patterns [python] ([#4962](https://github.com/taskforcesh/bullmq/issues/4962)) ([b3122ce](https://github.com/taskforcesh/bullmq/commit/b3122cebf590bc1bae290cc8d80637fdcce878ae))

## [3.4.1](https://github.com/taskforcesh/bullmq/compare/vpy3.4.0...vpy3.4.1) (2026-10-18)


### Bug Fixes

* **job:** keep the latest stack traces when stackTraceLimit is set [python] ([#4955](https://github.com/taskforcesh/bullmq/issues/4955)) ([588bbf7](https://github.com/taskforcesh/bullmq/commit/588bbf774d1e287145154ff9d887265cbb573ddd))

# [3.4.0](https://github.com/taskforcesh/bullmq/compare/vpy3.3.4...vpy3.4.0) (2026-10-15)


### Features

* **connection:** accept a redis-py RedisCluster client [python] ([#4873](https://github.com/taskforcesh/bullmq/issues/4873)) ([10396b5](https://github.com/taskforcesh/bullmq/commit/10396b5248930309e6f832e4342d8c84a365a86e))

## [3.3.4](https://github.com/taskforcesh/bullmq/compare/vpy3.3.3...vpy3.3.4) (2026-10-14)


### Bug Fixes

* **job:** respect priority when retrying a finished job (python) (elixir) (rust) (dotnet) ([#4926](https://github.com/taskforcesh/bullmq/issues/4926)) ([afc9711](https://github.com/taskforcesh/bullmq/commit/afc9711a89fe9e38547f09a79bce4566049266c0))
* **queue:** move children retried by retryJobs back to their parent's dependencies ([#4879](https://github.com/taskforcesh/bullmq/issues/4879)) (python)(elixir)(php)(rust)(dotnet) ([3d82850](https://github.com/taskforcesh/bullmq/commit/3d828501874eede00b997902068d301803b64c0f)), closes [#4236](https://github.com/taskforcesh/bullmq/issues/4236)

## [3.3.3](https://github.com/taskforcesh/bullmq/compare/vpy3.3.2...vpy3.3.3) (2026-10-10)


### Bug Fixes

* **job:** use Optional for parameters defaulting to None [python] ([#4908](https://github.com/taskforcesh/bullmq/issues/4908)) fixes [#4905](https://github.com/taskforcesh/bullmq/issues/4905) ([5232e19](https://github.com/taskforcesh/bullmq/commit/5232e1957b4c6d4da9e032593c760b9cfa1d1b79))

## [3.3.2](https://github.com/taskforcesh/bullmq/compare/vpy3.3.1...vpy3.3.2) (2026-10-08)


### Bug Fixes

* **deps:** accept a compatible redis-py range instead of an exact pin [python] ([#4875](https://github.com/taskforcesh/bullmq/issues/4875)) ([ab38089](https://github.com/taskforcesh/bullmq/commit/ab38089d0af8bdab78741918fd35835149dd1082))

## [3.3.1](https://github.com/taskforcesh/bullmq/compare/vpy3.3.0...vpy3.3.1) (2026-10-07)


### Bug Fixes

* **lock-manager:** renew locks with the atomic extendLocks script [python] ([#4872](https://github.com/taskforcesh/bullmq/issues/4872)) ([b1d410e](https://github.com/taskforcesh/bullmq/commit/b1d410ea524a9ac4d2b739640b72ded97bc47b0c))

# [3.3.0](https://github.com/taskforcesh/bullmq/compare/vpy3.2.8...vpy3.3.0) (2026-09-30)


### Features

* **queue:** support getJob method [python] ([#4848](https://github.com/taskforcesh/bullmq/issues/4848)) ref [#4840](https://github.com/taskforcesh/bullmq/issues/4840) ([38c5bd7](https://github.com/taskforcesh/bullmq/commit/38c5bd7892e0d112b6d8c38218d6cd27f831f016))

## [3.2.8](https://github.com/taskforcesh/bullmq/compare/vpy3.2.7...vpy3.2.8) (2026-09-29)


### Bug Fixes

* **deps:** update dependency msgpack to v1.2.3 [python] ([#4842](https://github.com/taskforcesh/bullmq/issues/4842)) ([d1a43ab](https://github.com/taskforcesh/bullmq/commit/d1a43ab7aa50200cbb7c48b098d2be8690550617))

## [3.2.7](https://github.com/taskforcesh/bullmq/compare/vpy3.2.6...vpy3.2.7) (2026-09-25)


### Bug Fixes

* **worker:** eliminate close and pause latency on idle queue [python] ([#4670](https://github.com/taskforcesh/bullmq/issues/4670)) fixes [#4597](https://github.com/taskforcesh/bullmq/issues/4597) ([3b404f6](https://github.com/taskforcesh/bullmq/commit/3b404f648898884530b25900f81aa5ea38209b8c))

## [3.2.6](https://github.com/taskforcesh/bullmq/compare/vpy3.2.5...vpy3.2.6) (2026-09-21)


### Bug Fixes

* **deps:** update dependency virtualenv to v21.9.0 [python] ([#4798](https://github.com/taskforcesh/bullmq/issues/4798)) ([f8056ed](https://github.com/taskforcesh/bullmq/commit/f8056ed3cafb06a69b8e2306e0d2019f18c6f557))

## [3.2.5](https://github.com/taskforcesh/bullmq/compare/vpy3.2.4...vpy3.2.5) (2026-09-19)


### Bug Fixes

* **deps:** update dependency virtualenv to v21.7.16 [python] ([#4787](https://github.com/taskforcesh/bullmq/issues/4787)) ([0a49ff6](https://github.com/taskforcesh/bullmq/commit/0a49ff68808f774471634812c5b9b57ee51d7075))

## [3.2.4](https://github.com/taskforcesh/bullmq/compare/vpy3.2.3...vpy3.2.4) (2026-09-18)


### Bug Fixes

* **deps:** update python dependencies [python] ([#4774](https://github.com/taskforcesh/bullmq/issues/4774)) ([063e6c8](https://github.com/taskforcesh/bullmq/commit/063e6c8d6e4082e37cff9a61f7435c799d1bd589))

## [3.2.3](https://github.com/taskforcesh/bullmq/compare/vpy3.2.2...vpy3.2.3) (2026-09-18)


### Bug Fixes

* **deduplication:** remove deduplication key if job key does not longer exist (python) (elixir) (php) (rust) (dotnet) ([#4768](https://github.com/taskforcesh/bullmq/issues/4768)) ([75bb3a0](https://github.com/taskforcesh/bullmq/commit/75bb3a059ff214b419553822d41d3e8eaff7e888))

## [3.2.2](https://github.com/taskforcesh/bullmq/compare/vpy3.2.1...vpy3.2.2) (2026-09-14)


### Bug Fixes

* **deps:** update dependency semver to v3.1.0 [python] ([#4740](https://github.com/taskforcesh/bullmq/issues/4740)) ([3b3b927](https://github.com/taskforcesh/bullmq/commit/3b3b927d6bdf5b8a283198bda392514780ef2668))

## [3.2.1](https://github.com/taskforcesh/bullmq/compare/vpy3.2.0...vpy3.2.1) (2026-09-01)


### Bug Fixes

* **deps:** update dependency psycopg to v3.3.5 [python] ([#4668](https://github.com/taskforcesh/bullmq/issues/4668)) ([63cee3f](https://github.com/taskforcesh/bullmq/commit/63cee3f977a13304a4e6b07262db15bfad3eb436))

# [3.2.0](https://github.com/taskforcesh/bullmq/compare/vpy3.1.1...vpy3.2.0) (2026-08-31)


### Features

* **queue:** support getDeduplicationJobId method [python] ([#4655](https://github.com/taskforcesh/bullmq/issues/4655)) ref [#4647](https://github.com/taskforcesh/bullmq/issues/4647) ([903f017](https://github.com/taskforcesh/bullmq/commit/903f0171a2da4983ec3d23a978dc3e9ab19e85e6))

## [3.1.1](https://github.com/taskforcesh/bullmq/compare/vpy3.1.0...vpy3.1.1) (2026-08-29)


### Bug Fixes

* **deps:** update python dependencies [python] ([#4650](https://github.com/taskforcesh/bullmq/issues/4650)) ([a0467eb](https://github.com/taskforcesh/bullmq/commit/a0467eb8fd6b5a53489231b62d5a44a2c5a5c705))
* **worker:** delegate maximumBlockTimeout to the backend (python) ([#4644](https://github.com/taskforcesh/bullmq/issues/4644)) ([ea4543c](https://github.com/taskforcesh/bullmq/commit/ea4543cc78aa11935ed5e9af7d4b47fd3e23aea0))

# [3.1.0](https://github.com/taskforcesh/bullmq/compare/vpy3.0.6...vpy3.1.0) (2026-08-28)


### Features

* **job:** add DelayedError and Job.moveToDelayed for processor-controlled delays [python] ([#4635](https://github.com/taskforcesh/bullmq/issues/4635)) ([5251710](https://github.com/taskforcesh/bullmq/commit/5251710a161a676f1509b751c92a10128d057cdc))

## [3.0.6](https://github.com/taskforcesh/bullmq/compare/vpy3.0.5...vpy3.0.6) (2026-08-25)


### Performance Improvements

* **queue:** do not affect rate limit when processing deferred failures (python) (elixir) (rust) (dotnet) ([#4607](https://github.com/taskforcesh/bullmq/issues/4607)) ([ec4be04](https://github.com/taskforcesh/bullmq/commit/ec4be04c04725f5e341920ddef98adf7874a41d5))

## [3.0.5](https://github.com/taskforcesh/bullmq/compare/vpy3.0.4...vpy3.0.5) (2026-08-25)


### Bug Fixes

* **worker:** store failed reason without extra JSON encoding [python] ([#4615](https://github.com/taskforcesh/bullmq/issues/4615)) fixes [#4596](https://github.com/taskforcesh/bullmq/issues/4596) ([57b6b43](https://github.com/taskforcesh/bullmq/commit/57b6b4362d5f967813f713f6651f414ffa1416d4))

## [3.0.4](https://github.com/taskforcesh/bullmq/compare/vpy3.0.3...vpy3.0.4) (2026-08-05)


### Bug Fixes

* **scheduler:** make job schedulers advance and support the postgres backend [python] fixes [#4483](https://github.com/taskforcesh/bullmq/issues/4483) ([#4498](https://github.com/taskforcesh/bullmq/issues/4498)) ([5eb9dca](https://github.com/taskforcesh/bullmq/commit/5eb9dca3050b472cc0f72a1fc0cb491b32b705d3))

## [3.0.3](https://github.com/taskforcesh/bullmq/compare/vpy3.0.2...vpy3.0.3) (2026-08-01)


### Bug Fixes

* **deps:** update python dependencies [python] ([#4453](https://github.com/taskforcesh/bullmq/issues/4453)) ([e58f9e1](https://github.com/taskforcesh/bullmq/commit/e58f9e1892463da4ca411506d66ee01413e5daeb))

## [3.0.2](https://github.com/taskforcesh/bullmq/compare/vpy3.0.1...vpy3.0.2) (2026-07-31)


### Bug Fixes

* **deps:** update dependency redis to v7.4.1 ([#4426](https://github.com/taskforcesh/bullmq/issues/4426)) ([2ac754f](https://github.com/taskforcesh/bullmq/commit/2ac754fd718927e2c0043d6d7787de32d0d196f7))
* **postgres:** drop redundant bullmq_ prefix from schema objects ([#4436](https://github.com/taskforcesh/bullmq/issues/4436)) (elixir) (python) (node) ([067a73f](https://github.com/taskforcesh/bullmq/commit/067a73f3666a493c36c03ec2cca8228ae149f043))

## [3.0.1](https://github.com/taskforcesh/bullmq/compare/vpy3.0.0...vpy3.0.1) (2026-07-31)


### Bug Fixes

* add missing sql files to release packages (elixir) (python) ([#4413](https://github.com/taskforcesh/bullmq/issues/4413)) ([a138230](https://github.com/taskforcesh/bullmq/commit/a1382307c1d0b8b185e16443daad6f221067f55d))

# [3.0.0](https://github.com/taskforcesh/bullmq/compare/vpy2.26.0...vpy3.0.0) (2026-07-30)


### Features

* release BullMQ v3 with pluggable queue backends (php) (python) (elixir) ([e1f86ef](https://github.com/taskforcesh/bullmq/commit/e1f86effc5bddda5b70d890866d9a490555e41ff))
* Introduce the IQueueBackend abstraction, Redis and PostgreSQL backends, and the accompanying v3 updates across the supported language clients.

### BREAKING CHANGES

* High-level classes no longer expose Redis internals. The optional Connection constructor parameter is replaced by an optional BackendFactory. Queue#client, Queue#redisVersion, Queue#databaseType, Worker#blockingClient, and FlowProducer#client are removed. Access the raw Redis client through the RedisQueueBackend returned by getBackend(). Worker#waitUntilReady() now resolves to void instead of the Redis client.
* The deprecated debounce option and Job#debounceId property are removed. Use deduplication and Job#deduplicationId instead.
* The deprecated debounced event is removed. Listen for the deduplicated event instead.
* FlowJob now distinguishes parent and leaf nodes. Deduplication is no longer allowed on parent flow nodes.
* The paused job state is removed from JobType and from the default Queue#getJobCounts() result. Jobs in a paused queue are represented as waiting.
* The public Redis implementation exports Scripts, createScripts, JobJsonRaw, and RedisJobOptions are removed. Use the backend APIs instead.
