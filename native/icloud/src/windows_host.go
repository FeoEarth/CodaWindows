// SPDX-License-Identifier: AGPL-3.0-or-later
package main

import (
	"bufio"
	"os"
)

// Only the owning desktop process holds these pipes. No command-line login data.
func main() {
	input := bufio.NewScanner(os.Stdin)
	input.Buffer(make([]byte, 65536), 34<<20)
	output := bufio.NewWriterSize(os.Stdout, 65536)
	for input.Scan() {
		res := runBytes(input.Bytes())
		if _, err := output.Write(res); err != nil {
			return
		}
		if err := output.WriteByte('\n'); err != nil {
			return
		}
		if err := output.Flush(); err != nil {
			return
		}
	}
}
