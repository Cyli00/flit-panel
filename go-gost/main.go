package main

import (
	"context"
	"flag"
	"fmt"
	"github.com/go-gost/x/agent"
	"log"
	_ "net/http/pprof"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/go-gost/core/logger"
	xlogger "github.com/go-gost/x/logger"
	"github.com/go-gost/x/service"
	"github.com/judwhite/go-svc"
)

type stringList []string

func (l *stringList) String() string {
	return fmt.Sprintf("%s", *l)
}
func (l *stringList) Set(value string) error {
	*l = append(*l, value)
	return nil
}

var (
	cfgFile      string
	outputFormat string
	services     stringList
	nodes        stringList
	debug        bool
	trace        bool
	apiAddr      string
	metricsAddr  string
)

func init() {
	log.SetFlags(log.LstdFlags | log.Lshortfile | log.Lmicroseconds)

	args := strings.Join(os.Args[1:], "  ")

	if strings.Contains(args, " -- ") {
		var (
			wg  sync.WaitGroup
			ret int
		)

		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()

		for wid, wargs := range strings.Split(" "+args+" ", " -- ") {
			wg.Add(1)
			go func(wid int, wargs string) {
				defer wg.Done()
				defer cancel()
				worker(wid, strings.Split(wargs, "  "), &ctx, &ret)
			}(wid, strings.TrimSpace(wargs))
		}

		wg.Wait()

		os.Exit(ret)
	}
}

func worker(id int, args []string, ctx *context.Context, ret *int) {
	cmd := exec.CommandContext(*ctx, os.Args[0], args...)

	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	cmd.Env = append(os.Environ(), fmt.Sprintf("_GOST_ID=%d", id))

	if err := cmd.Run(); err != nil {
		log.Fatal(err)
	}
	if cmd.ProcessState.Exited() {
		*ret = cmd.ProcessState.ExitCode()
	}
}

func parseFlags() {
	var printVersion bool
	var enroll, check, renew bool
	var previous string
	flag.BoolVar(&enroll, "enroll", false, "enroll using an invitation on stdin")
	flag.StringVar(&previous, "previous", "", "previous node configuration")
	flag.BoolVar(&check, "check", false, "check agent identity")
	flag.BoolVar(&renew, "renew", false, "renew node certificate")

	flag.Var(&services, "L", "service list")
	flag.Var(&nodes, "F", "chain node list")
	flag.StringVar(&cfgFile, "C", "", "configuration file")
	flag.BoolVar(&printVersion, "V", false, "print version")
	flag.StringVar(&outputFormat, "O", "", "output format, one of yaml|json format")
	flag.BoolVar(&debug, "D", false, "debug mode")
	flag.BoolVar(&trace, "DD", false, "trace mode")
	flag.StringVar(&apiAddr, "api", "", "api service address")
	flag.StringVar(&metricsAddr, "metrics", "", "metrics service address")
	flag.Parse()

	if enroll || check || renew {
		if err := manageIdentity(enroll, check, renew, previous); err != nil {
			log.Fatal(err)
		}
		os.Exit(0)
	}

	if printVersion {
		fmt.Fprintf(os.Stdout, "gost %s (%s %s/%s)\n",
			version, runtime.Version(), runtime.GOOS, runtime.GOARCH)
		os.Exit(0)
	}
}

func manageIdentity(enroll, check, renew bool, previous string) error {
	if (enroll && (check || renew)) || (check && renew) {
		return fmt.Errorf("一次只能执行一种证书操作")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	if enroll {
		return agent.Enroll(ctx, os.Stdin, previous, "config.json", os.Getenv("FLIT_CA_SHA256"))
	}
	c, err := agent.Open("config.json")
	if err != nil {
		return err
	}
	defer c.Close()
	if renew {
		return c.Renew(ctx)
	}
	state, err := c.Check(ctx)
	if err == nil {
		fmt.Println(state)
	}
	return err
}

func main() {
	parseFlags()
	client, err := agent.Open("config.json")
	if err != nil {
		log.Fatal(err)
	}
	defer client.Close()
	agent.SetManagement(client)
	service.SetProtocolBlock(client.Protocols())
	logger.SetDefault(xlogger.NewLogger())
	if err := svc.Run(&program{client: client}); err != nil {
		logger.Default().Fatal(err)
	}
}

// GOOS=linux GOARCH=amd64 go build -ldflags="-s -w" -o gost
// upx --best --lzma gost
