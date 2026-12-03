import os

# tests never write to the real ~/.paa-hub/timing.log
os.environ["PAA_NO_TIMING"] = "1"
