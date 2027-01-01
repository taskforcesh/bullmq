## [1.4.3](https://github.com/taskforcesh/bullmq/compare/vnet1.4.2...vnet1.4.3) (2026-12-31)

### Bug Fixes

* **drain:** keep job scheduler jobs in wait and paused lists (python) (elixir) (rust) (dotnet) (golang) ([#5240](https://github.com/taskforcesh/bullmq/issues/5240)) ([cae5f0a](https://github.com/taskforcesh/bullmq/commit/cae5f0a989f357d0b8de95e0213f80dce7623aad))

## [1.4.2](https://github.com/taskforcesh/bullmq/compare/vnet1.4.1...vnet1.4.2) (2026-12-30)

### Bug Fixes

* **queue:** keep priority when promoting or retrying jobs in bulk (python) (php) (rust) (dotnet) (golang) ([#5057](https://github.com/taskforcesh/bullmq/issues/5057)) ([4586d4d](https://github.com/taskforcesh/bullmq/commit/4586d4d20ec57d4398c000e4d79c0275f7a80435)), closes [#5056](https://github.com/taskforcesh/bullmq/issues/5056)

## [1.4.1](https://github.com/taskforcesh/bullmq/compare/vnet1.4.0...vnet1.4.1) (2026-12-19)


### Bug Fixes

* **rate-limit:** use global duration over worker limiter (python) (elixir) (rust) (dotnet) (golang) ([#5330](https://github.com/taskforcesh/bullmq/issues/5330)) ([d4d5367](https://github.com/taskforcesh/bullmq/commit/d4d536705f40f6d7da6b83e1cebd3d00c8174c6f))

# [1.4.0](https://github.com/taskforcesh/bullmq/compare/vnet1.3.8...vnet1.4.0) (2026-11-26)


### Features

* **flow:** support child failure options, rate limiting and getFlow [dotnet] ([#5211](https://github.com/taskforcesh/bullmq/issues/5211)) ([526668f](https://github.com/taskforcesh/bullmq/commit/526668f2c5e6de9d5d664df577f09a6bdccac1b4))

## [1.3.8](https://github.com/taskforcesh/bullmq/compare/vnet1.3.7...vnet1.3.8) (2026-11-24)


### Bug Fixes

* **postgres:** validate the lock token in move_active_to_wait (python) (elixir) (dotnet) ([#5215](https://github.com/taskforcesh/bullmq/issues/5215)) ([c105166](https://github.com/taskforcesh/bullmq/commit/c105166858ca2244d18130229befb920d1704927))

## [1.3.7](https://github.com/taskforcesh/bullmq/compare/vnet1.3.6...vnet1.3.7) (2026-11-19)

### Bug Fixes

* **postgres:** share the migration ledger with the other runtimes [dotnet] ([#5162](https://github.com/taskforcesh/bullmq/issues/5162)) ([04071ca](https://github.com/taskforcesh/bullmq/commit/04071cad240dc706e8fcb8d44e53dd8d835557ec))

## [1.3.6](https://github.com/taskforcesh/bullmq/compare/vnet1.3.5...vnet1.3.6) (2026-11-19)

### Bug Fixes

* **worker:** retry failed jobs according to attempts and backoff [dotnet] ([#5161](https://github.com/taskforcesh/bullmq/issues/5161)) ([02c3725](https://github.com/taskforcesh/bullmq/commit/02c372557b585f5e179c6ad868b06a283593286b))

## [1.3.5](https://github.com/taskforcesh/bullmq/compare/vnet1.3.4...vnet1.3.5) (2026-11-19)

### Performance Improvements

* **worker:** fetch the next job when finishing the current one [dotnet] ([#5164](https://github.com/taskforcesh/bullmq/issues/5164)) ([b613f6a](https://github.com/taskforcesh/bullmq/commit/b613f6a259b874085475695887c2238fb57ac2d5))

## [1.3.4](https://github.com/taskforcesh/bullmq/compare/vnet1.3.3...vnet1.3.4) (2026-11-19)

### Bug Fixes

* **worker:** honor removeOnComplete and removeOnFail [dotnet] ([#5159](https://github.com/taskforcesh/bullmq/issues/5159)) ([5a94286](https://github.com/taskforcesh/bullmq/commit/5a942867bc94d74dc3daeccdd1d216d0ed2c6b67))

## [1.3.3](https://github.com/taskforcesh/bullmq/compare/vnet1.3.2...vnet1.3.3) (2026-11-19)


### Performance Improvements

* **postgres:** run queries on a connection pool [dotnet] ([#5165](https://github.com/taskforcesh/bullmq/issues/5165)) ([fe16c8c](https://github.com/taskforcesh/bullmq/commit/fe16c8cf662109ddffc978ea6c1771474457bef8))

## [1.3.2](https://github.com/taskforcesh/bullmq/compare/vnet1.3.1...vnet1.3.2) (2026-11-19)


### Bug Fixes

* **postgres:** don't report a claimable job while the queue is maxed (python)(elixir)(dotnet) ([#5163](https://github.com/taskforcesh/bullmq/issues/5163)) ([42745d5](https://github.com/taskforcesh/bullmq/commit/42745d5e29fae50bf5f255bf2285cde903c2497a))
* **worker:** fail jobs with a deferred failure instead of processing them [dotnet] ([#5157](https://github.com/taskforcesh/bullmq/issues/5157)) ([1877758](https://github.com/taskforcesh/bullmq/commit/187775816ea03e8f7144049b313029a0472d4f1e))
* **worker:** wait out the rate limit instead of polling for jobs [dotnet] ([#5158](https://github.com/taskforcesh/bullmq/issues/5158)) ([7f2ac2b](https://github.com/taskforcesh/bullmq/commit/7f2ac2b3b0b662c0aa91721c6e74fa965ce62ac2))

## [1.3.1](https://github.com/taskforcesh/bullmq/compare/vnet1.3.0...vnet1.3.1) (2026-11-12)


### Bug Fixes

* **flow:** remove deduplication key that is associated with parent job that is removed (python) (elixir) (php) (rust) (dotnet) ([#5078](https://github.com/taskforcesh/bullmq/issues/5078)) ([2353552](https://github.com/taskforcesh/bullmq/commit/2353552f1e9f55db2bdfa5bdcf604e2cead7972a))

# [1.3.0](https://github.com/taskforcesh/bullmq/compare/vnet1.2.3...vnet1.3.0) (2026-11-04)


### Features

* **deduplication:** support schedule option (python) (elixir) (php) (rust) (dotnet) ([#5048](https://github.com/taskforcesh/bullmq/issues/5048)) ([31b151d](https://github.com/taskforcesh/bullmq/commit/31b151d3236183e3707f178a1b4c79b83f607bdf))

## [1.2.3](https://github.com/taskforcesh/bullmq/compare/vnet1.2.2...vnet1.2.3) (2026-10-28)


### Bug Fixes

* **flow:** defer parent release until all children are added (python) (elixir) (rust) (dotnet) ([#4988](https://github.com/taskforcesh/bullmq/issues/4988)) fixes [#4944](https://github.com/taskforcesh/bullmq/issues/4944) ([0e1a990](https://github.com/taskforcesh/bullmq/commit/0e1a990ebcb704c3a8e1b9dae564665ba6487219))

## [1.2.2](https://github.com/taskforcesh/bullmq/compare/vnet1.2.1...vnet1.2.2) (2026-10-14)


### Bug Fixes

* **job:** respect priority when retrying a finished job (python) (elixir) (rust) (dotnet) ([#4926](https://github.com/taskforcesh/bullmq/issues/4926)) ([afc9711](https://github.com/taskforcesh/bullmq/commit/afc9711a89fe9e38547f09a79bce4566049266c0))
* **queue:** move children retried by retryJobs back to their parent's dependencies ([#4879](https://github.com/taskforcesh/bullmq/issues/4879)) (python)(elixir)(php)(rust)(dotnet) ([3d82850](https://github.com/taskforcesh/bullmq/commit/3d828501874eede00b997902068d301803b64c0f)), closes [#4236](https://github.com/taskforcesh/bullmq/issues/4236)

## [1.2.1](https://github.com/taskforcesh/bullmq/compare/vnet1.2.0...vnet1.2.1) (2026-09-18)


### Bug Fixes

* **deduplication:** remove deduplication key if job key does not longer exist (python) (elixir) (php) (rust) (dotnet) ([#4768](https://github.com/taskforcesh/bullmq/issues/4768)) ([75bb3a0](https://github.com/taskforcesh/bullmq/commit/75bb3a059ff214b419553822d41d3e8eaff7e888))

# [1.2.0](https://github.com/taskforcesh/bullmq/compare/vnet1.1.1...vnet1.2.0) (2026-09-12)


### Features

* **delayed:** support DelayedException [dotnet] ([#4718](https://github.com/taskforcesh/bullmq/issues/4718)) ([e97e813](https://github.com/taskforcesh/bullmq/commit/e97e8135781402357acb77cbf8349ae4845e7516))

## [1.1.1](https://github.com/taskforcesh/bullmq/compare/vnet1.1.0...vnet1.1.1) (2026-08-25)


### Performance Improvements

* **queue:** do not affect rate limit when processing deferred failures (python) (elixir) (rust) (dotnet) ([#4607](https://github.com/taskforcesh/bullmq/issues/4607)) ([ec4be04](https://github.com/taskforcesh/bullmq/commit/ec4be04c04725f5e341920ddef98adf7874a41d5))

# [1.1.0](https://github.com/taskforcesh/bullmq/compare/vnet1.0.0...vnet1.1.0) (2026-08-12)


### Features

* **queue:** support getCountsPerPriority method [elixir] [dotnet] ([#4535](https://github.com/taskforcesh/bullmq/issues/4535)) ([2f5ea2c](https://github.com/taskforcesh/bullmq/commit/2f5ea2c1648e526b1a689b581a7952fb5ee13610))

# 1.0.0 (2026-08-05)


### Features

* initial implementation of the dotnet port [dotnet] ([#4457](https://github.com/taskforcesh/bullmq/issues/4457)) ([9aab10d](https://github.com/taskforcesh/bullmq/commit/9aab10daa3ce0242055c0e334fac44b12c803243))
