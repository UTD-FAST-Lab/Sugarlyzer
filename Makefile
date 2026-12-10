.PHONY: test test-unit test-integration

test: test-unit test-integration

# Unit tests for the tester module. IntegrationSuite skips itself outside Docker.
test-unit:
	sbt tester/test

# IntegrationSuite, run in the Docker `integration` stage where SugarC exists.
test-integration:
	docker build --platform linux/amd64 --target integration .
