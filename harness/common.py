"""Shared settings for the harness scripts. Override with environment variables."""
import os

import psycopg

API_URL = os.environ.get("API_URL", "http://localhost:8080")          # nginx
PAYMENT_URL = os.environ.get("PAYMENT_URL", "http://localhost:8000")  # mock payment admin
PG_DSN = os.environ.get("PG_DSN", "postgresql://inventory:inventory@localhost:15432/inventory")

# Seeded nodes sit around this point; customers are drawn from the same box.
CENTER_LAT, CENTER_LON = 12.97, 77.59

# The crash matrix's own SKU: plenty of stock at W1, so earlier crash points can't run later ones dry.
CRASH_NODE, CRASH_SKU, CRASH_UNITS = "W1", "CRASH-SKU", 200


def connect() -> psycopg.Connection:
    return psycopg.connect(PG_DSN, autocommit=True)
