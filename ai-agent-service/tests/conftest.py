import os

# Apply before app.main constructs its module-level application.
os.environ["LLM_ENABLED"] = "0"
