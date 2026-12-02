# IBM BAMOE LAB

| Folder | BAMOE version | Issue |
|---|---|---|
| [signal-reproducer](signal-reproducer/README.md) | 9.4.2-ibm-0002 | `ProcessService.signalProcessInstance` reads the payload of every instance waiting for the same signal in order to signal one. Signal time grows with the number of waiting instances; under concurrent load the application runs out of memory and database connections. |
| [signal-reproducer-fixed](signal-reproducer-fixed) | 9.7.0-ibm-0004 | Same reproducer on the version that contains the fix: `signalProcessInstance` loads only the target instance. |

