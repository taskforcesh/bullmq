## [0.2.3](https://github.com/taskforcesh/bullmq/compare/golang%2Fv0.2.2...golang%2Fv0.2.3) (2026-12-31)

### Bug Fixes

* **drain:** keep job scheduler jobs in wait and paused lists (python) (elixir) (rust) (dotnet) (golang) ([#5240](https://github.com/taskforcesh/bullmq/issues/5240)) ([cae5f0a](https://github.com/taskforcesh/bullmq/commit/cae5f0a989f357d0b8de95e0213f80dce7623aad))

## [0.2.2](https://github.com/taskforcesh/bullmq/compare/golang%2Fv0.2.1...golang%2Fv0.2.2) (2026-12-30)

### Bug Fixes

* **queue:** keep priority when promoting or retrying jobs in bulk (python) (php) (rust) (dotnet) (golang) ([#5057](https://github.com/taskforcesh/bullmq/issues/5057)) ([4586d4d](https://github.com/taskforcesh/bullmq/commit/4586d4d20ec57d4398c000e4d79c0275f7a80435)), closes [#5056](https://github.com/taskforcesh/bullmq/issues/5056)

## [0.2.1](https://github.com/taskforcesh/bullmq/compare/golang%2Fv0.2.0...golang%2Fv0.2.1) (2026-12-26)

### Bug Fixes

* **deps:** update security patches [golang] [security] [golang] ([#5372](https://github.com/taskforcesh/bullmq/issues/5372)) ([c91862e](https://github.com/taskforcesh/bullmq/commit/c91862e813c9e1076db25b0a0c155da908b03775))
* **worker:** never block for less than 2ms [python] [elixir] [rust] [golang] ([#5423](https://github.com/taskforcesh/bullmq/issues/5423)) ref [#3516](https://github.com/taskforcesh/bullmq/issues/3516) ([25cecd9](https://github.com/taskforcesh/bullmq/commit/25cecd9922af15710f064361af69d2ba72b74ae8))

# [0.2.0](https://github.com/taskforcesh/bullmq/compare/golang/v0.1.0...golang/v0.2.0) (2026-12-19)


### Bug Fixes

* **rate-limit:** use global duration over worker limiter (python) (elixir) (rust) (dotnet) (golang) ([#5330](https://github.com/taskforcesh/bullmq/issues/5330)) ([d4d5367](https://github.com/taskforcesh/bullmq/commit/d4d536705f40f6d7da6b83e1cebd3d00c8174c6f))


### Features

* use lock manager under worker class [golang] ([#5301](https://github.com/taskforcesh/bullmq/issues/5301)) ([58bf25e](https://github.com/taskforcesh/bullmq/commit/58bf25e8f59023b7175d7b176a31bf758a7751c5))

# [0.1.0](https://github.com/taskforcesh/bullmq/compare/golang/v0.0.0...golang/v0.1.0) (2026-11-25)


### Features

* initial go implementation [golang] ([#4929](https://github.com/taskforcesh/bullmq/issues/4929)) ([8165bb7](https://github.com/taskforcesh/bullmq/commit/8165bb721da548456e9e9910dd9cca38b8503911))
