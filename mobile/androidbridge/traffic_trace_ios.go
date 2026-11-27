package androidbridge

import "time"

func installTunnelTrace() (func(), func(traceDialOutcome, time.Duration)) { return func() {}, nil }
func stopTunnelTrace()                                                    {}
