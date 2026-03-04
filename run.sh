#!/bin/bash
mvn compile exec:java -q 2>&1 | head -20
