args ?=
JAVA ?= java
JAVAC ?= javac
mode ?= linux

build:
ifeq ($(mode),linux)
	$(JAVAC) -d ./bin -encoding UTF-8 -sourcepath ./src -cp "./bin:./libs" ./src/*.java
else ifeq ($(mode),windows)
	$(JAVAC) -d ./bin -encoding UTF-8 -sourcepath ./src -cp "./bin;./libs" ./src/*.java
else
	@echo "Mode not found"
endif
run:
ifeq ($(mode),linux)
	$(JAVA) -Dfile.encoding=UTF-8 -cp "./bin:./libs" Main $(args)
else ifeq ($(mode),windows)
	$(JAVA) -Dfile.encoding=UTF-8 -cp "./bin;./libs" Main $(args)
else
	@echo "Mode not found"
endif