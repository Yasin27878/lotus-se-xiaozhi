package main

import (
	"encoding/binary"
	"fmt"
	"net"
	"os"
	"os/signal"
	"syscall"
	"time"
	"unsafe"
)

const (
	inputDev   = "/dev/input/event1"
	uinputDev  = "/dev/uinput"
	xzSockName = "@lotus_xz_ctl"

	evSyn      = 0x00
	evKey      = 0x01
	synReport  = 0
	keyMute    = 113
	keyVolDown = 114
	keyVolUp   = 115
	keyPower   = 116
	keyMenu    = 139

	eviocGrab    = 0x40044590
	uiDevCreate  = 0x5501
	uiDevDestroy = 0x5502
	uiSetEvBit   = 0x40045564
	uiSetKeyBit  = 0x40045565
	busVirtual   = 0x06

	wakeLockPath   = "/sys/power/wake_lock"
	wakeUnlockPath = "/sys/power/wake_unlock"
	keyWakeLock    = "lotus_keyd"
)

func writeSysfs(path, val string) {
	f, err := os.OpenFile(path, os.O_WRONLY, 0)
	if err != nil {
		return
	}
	_, _ = f.WriteString(val)
	_ = f.Close()
}

type inputEvent struct {
	Sec   int32
	Usec  int32
	Type  uint16
	Code  uint16
	Value int32
}

type inputID struct {
	Bustype uint16
	Vendor  uint16
	Product uint16
	Version uint16
}

type uinputUserDev struct {
	Name      [80]byte
	ID        inputID
	FFEffects uint32
	AbsMax    [64]int32
	AbsMin    [64]int32
	AbsFuzz   [64]int32
	AbsFlat   [64]int32
}

func ioctl(fd uintptr, req uintptr, val uintptr) error {
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, fd, req, val)
	if errno != 0 {
		return errno
	}
	return nil
}

func setupUinput() (*os.File, error) {
	f, err := os.OpenFile(uinputDev, os.O_WRONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	fd := f.Fd()
	for _, c := range []struct{ req, val uintptr }{
		{uiSetEvBit, evKey},
		{uiSetEvBit, evSyn},
		{uiSetKeyBit, keyVolUp},
		{uiSetKeyBit, keyVolDown},
	} {
		if err := ioctl(fd, c.req, c.val); err != nil {
			f.Close()
			return nil, fmt.Errorf("uinput ioctl 0x%x: %w", c.req, err)
		}
	}

	var uud uinputUserDev
	copy(uud.Name[:], "lotus-kpd-proxy")
	uud.ID = inputID{Bustype: busVirtual, Vendor: 0x0e8d, Product: 0x6739, Version: 1}
	buf := (*[unsafe.Sizeof(uud)]byte)(unsafe.Pointer(&uud))[:]
	if _, err := f.Write(buf); err != nil {
		f.Close()
		return nil, err
	}
	if err := ioctl(fd, uiDevCreate, 0); err != nil {
		f.Close()
		return nil, fmt.Errorf("UI_DEV_CREATE: %w", err)
	}
	return f, nil
}

func forwardKeyTap(uf *os.File, code uint16) {
	down := inputEvent{Type: evKey, Code: code, Value: 1}
	up := inputEvent{Type: evKey, Code: code, Value: 0}
	syn := inputEvent{Type: evSyn, Code: synReport, Value: 0}
	_ = binary.Write(uf, binary.LittleEndian, &down)
	_ = binary.Write(uf, binary.LittleEndian, &syn)
	_ = binary.Write(uf, binary.LittleEndian, &up)
	_ = binary.Write(uf, binary.LittleEndian, &syn)
}

func sendXzCmd(cmd string) {
	go func() {
		conn, err := net.DialTimeout("unix", xzSockName, time.Second)
		if err != nil {
			fmt.Fprintf(os.Stderr, "[lotus_keyd] dial %s failed: %v\n", xzSockName, err)
			return
		}
		defer conn.Close()
		_ = conn.SetWriteDeadline(time.Now().Add(time.Second))
		_, _ = conn.Write([]byte(cmd + "\n"))
	}()
}

func main() {
	if len(os.Args) >= 3 && os.Args[1] == "-send" {
		conn, err := net.DialTimeout("unix", xzSockName, 2*time.Second)
		if err != nil {
			fmt.Fprintf(os.Stderr, "dial %s: %v\n", xzSockName, err)
			os.Exit(1)
		}
		_, _ = conn.Write([]byte(os.Args[2] + "\n"))
		conn.Close()
		fmt.Println("Sent:", os.Args[2])
		return
	}

	var inf *os.File
	var err error
	for i := 0; i < 30; i++ {
		inf, err = os.Open(inputDev)
		if err == nil {
			break
		}
		time.Sleep(200 * time.Millisecond)
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "[lotus_keyd] open %s: %v\n", inputDev, err)
		os.Exit(1)
	}
	defer inf.Close()

	uf, err := setupUinput()
	if err != nil {
		fmt.Fprintf(os.Stderr, "[lotus_keyd] setupUinput: %v\n", err)
		os.Exit(1)
	}
	defer func() {
		_ = ioctl(uf.Fd(), uiDevDestroy, 0)
		uf.Close()
	}()

	if err := ioctl(inf.Fd(), eviocGrab, 1); err != nil {
		fmt.Fprintf(os.Stderr, "[lotus_keyd] EVIOCGRAB failed: %v\n", err)
		os.Exit(1)
	}
	defer ioctl(inf.Fd(), eviocGrab, 0)
	defer writeSysfs(wakeUnlockPath, keyWakeLock)

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-sigCh
		writeSysfs(wakeUnlockPath, keyWakeLock)
		_ = ioctl(inf.Fd(), eviocGrab, 0)
		_ = ioctl(uf.Fd(), uiDevDestroy, 0)
		os.Exit(0)
	}()

	fmt.Fprintf(os.Stderr, "[lotus_keyd] Active! POWER(music/shutdown), MENU(xiaozhi), MUTE(BT), VOL(vol/track)\n")

	evCh := make(chan inputEvent, 32)
	go func() {
		var buf [16]byte
		for {
			n, rerr := inf.Read(buf[:])
			if rerr != nil {
				close(evCh)
				return
			}
			if n == 16 {
				var ev inputEvent
				ev.Sec = int32(binary.LittleEndian.Uint32(buf[0:4]))
				ev.Usec = int32(binary.LittleEndian.Uint32(buf[4:8]))
				ev.Type = binary.LittleEndian.Uint16(buf[8:10])
				ev.Code = binary.LittleEndian.Uint16(buf[10:12])
				ev.Value = int32(binary.LittleEndian.Uint32(buf[12:16]))
				evCh <- ev
			}
		}
	}()

	timerCh := make(chan string, 16)
	fireAfter := func(d time.Duration, tag string) *time.Timer {
		return time.AfterFunc(d, func() {
			select {
			case timerCh <- tag:
			default:
			}
		})
	}

	// POWER: single=MUSIC_TOGGLE, double=MUSIC_STOP, hold 2.5s=SHUTDOWN
	var powerDown bool
	var powerHoldFired bool
	var powerClicks int
	var powerHoldTimer *time.Timer
	var powerClickTimer *time.Timer

	// MENU (Voice): single=TOGGLE (zero delay), hold 1.2s=STOP
	var menuDown bool
	var menuHoldFired bool
	var menuHoldTimer *time.Timer

	// MUTE (BT): single=BT_WAKE, double=BT_TOGGLE, hold 1.2s=BT_DISCONNECT
	var muteDown bool
	var muteHoldFired bool
	var muteClicks int
	var muteHoldTimer *time.Timer
	var muteClickTimer *time.Timer

	// VOL+ / VOL-: short=native vol tap + LED, hold 0.8s=MUSIC_NEXT / MUSIC_PREV
	var volUpDown bool
	var volUpHoldFired bool
	var volUpHoldTimer *time.Timer

	var volDownDown bool
	var volDownHoldFired bool
	var volDownHoldTimer *time.Timer

	// Kernel wakelock guard: mtk-kpd's own wakelock expires in ~850ms, which can let
	// MT6739 re-enter Deep Sleep mid-long-press (1.2s/2.5s) or before @lotus_xz_ctl receives cmd.
	var keyWlHeld bool
	var keyWlTimer *time.Timer
	acquireKeyWL := func() {
		if keyWlTimer != nil {
			keyWlTimer.Stop()
			keyWlTimer = nil
		}
		if !keyWlHeld {
			writeSysfs(wakeLockPath, keyWakeLock)
			keyWlHeld = true
		}
	}
	releaseKeyWLNow := func() {
		if keyWlTimer != nil {
			keyWlTimer.Stop()
			keyWlTimer = nil
		}
		if keyWlHeld {
			writeSysfs(wakeUnlockPath, keyWakeLock)
			keyWlHeld = false
		}
	}
	scheduleKeyWLRelease := func() {
		if !keyWlHeld {
			return
		}
		if powerDown || menuDown || muteDown || volUpDown || volDownDown || powerClicks > 0 || muteClicks > 0 {
			return
		}
		if keyWlTimer != nil {
			keyWlTimer.Stop()
		}
		keyWlTimer = fireAfter(1500*time.Millisecond, "key_wl_release")
	}

	for {
		select {
		case ev, ok := <-evCh:
			if !ok {
				releaseKeyWLNow()
				return
			}
			// Ignore non-key and kernel auto-repeat (Value == 2)
			if ev.Type != evKey || (ev.Value != 0 && ev.Value != 1) {
				continue
			}
			if ev.Value == 1 {
				acquireKeyWL()
			}
			switch ev.Code {
			case keyPower:
				if ev.Value == 1 {
					powerDown = true
					powerHoldFired = false
					if powerHoldTimer != nil {
						powerHoldTimer.Stop()
					}
					powerHoldTimer = fireAfter(2500*time.Millisecond, "power_hold")
				} else if powerDown {
					powerDown = false
					if powerHoldTimer != nil {
						powerHoldTimer.Stop()
						powerHoldTimer = nil
					}
					if powerHoldFired {
						powerHoldFired = false
					} else {
						powerClicks++
						if powerClickTimer != nil {
							powerClickTimer.Stop()
						}
						powerClickTimer = fireAfter(380*time.Millisecond, "power_click")
					}
				}

			case keyMenu:
				if ev.Value == 1 {
					menuDown = true
					menuHoldFired = false
					if menuHoldTimer != nil {
						menuHoldTimer.Stop()
					}
					menuHoldTimer = fireAfter(1200*time.Millisecond, "menu_hold")
				} else if menuDown {
					menuDown = false
					if menuHoldTimer != nil {
						menuHoldTimer.Stop()
						menuHoldTimer = nil
					}
					if menuHoldFired {
						menuHoldFired = false
					} else {
						fmt.Fprintf(os.Stderr, "[lotus_keyd] MENU tap -> TOGGLE\n")
						sendXzCmd("TOGGLE")
					}
				}

			case keyMute:
				if ev.Value == 1 {
					muteDown = true
					muteHoldFired = false
					if muteHoldTimer != nil {
						muteHoldTimer.Stop()
					}
					muteHoldTimer = fireAfter(1200*time.Millisecond, "mute_hold")
				} else if muteDown {
					muteDown = false
					if muteHoldTimer != nil {
						muteHoldTimer.Stop()
						muteHoldTimer = nil
					}
					if muteHoldFired {
						muteHoldFired = false
					} else {
						muteClicks++
						if muteClickTimer != nil {
							muteClickTimer.Stop()
						}
						muteClickTimer = fireAfter(380*time.Millisecond, "mute_click")
					}
				}

			case keyVolUp:
				if ev.Value == 1 {
					volUpDown = true
					volUpHoldFired = false
					if volUpHoldTimer != nil {
						volUpHoldTimer.Stop()
					}
					volUpHoldTimer = fireAfter(800*time.Millisecond, "volup_hold")
				} else if volUpDown {
					volUpDown = false
					if volUpHoldTimer != nil {
						volUpHoldTimer.Stop()
						volUpHoldTimer = nil
					}
					if volUpHoldFired {
						volUpHoldFired = false
					} else {
						forwardKeyTap(uf, keyVolUp)
						sendXzCmd("VOL")
					}
				}

			case keyVolDown:
				if ev.Value == 1 {
					volDownDown = true
					volDownHoldFired = false
					if volDownHoldTimer != nil {
						volDownHoldTimer.Stop()
					}
					volDownHoldTimer = fireAfter(800*time.Millisecond, "voldown_hold")
				} else if volDownDown {
					volDownDown = false
					if volDownHoldTimer != nil {
						volDownHoldTimer.Stop()
						volDownHoldTimer = nil
					}
					if volDownHoldFired {
						volDownHoldFired = false
					} else {
						forwardKeyTap(uf, keyVolDown)
						sendXzCmd("VOL")
					}
				}
			}
			if ev.Value == 0 {
				scheduleKeyWLRelease()
			}

		case tag := <-timerCh:
			switch tag {
			case "key_wl_release":
				if !powerDown && !menuDown && !muteDown && !volUpDown && !volDownDown && powerClicks == 0 && muteClicks == 0 {
					releaseKeyWLNow()
				}
			case "power_hold":
				if powerDown {
					powerHoldFired = true
					powerClicks = 0
					if powerClickTimer != nil {
						powerClickTimer.Stop()
						powerClickTimer = nil
					}
					fmt.Fprintf(os.Stderr, "[lotus_keyd] POWER hold 2.5s -> SHUTDOWN\n")
					sendXzCmd("SHUTDOWN")
				}
			case "power_click":
				c := powerClicks
				powerClicks = 0
				if c == 1 {
					fmt.Fprintf(os.Stderr, "[lotus_keyd] POWER single -> MUSIC_TOGGLE\n")
					sendXzCmd("MUSIC_TOGGLE")
				} else if c >= 2 {
					fmt.Fprintf(os.Stderr, "[lotus_keyd] POWER double -> MUSIC_STOP\n")
					sendXzCmd("MUSIC_STOP")
				}
				scheduleKeyWLRelease()
			case "menu_hold":
				if menuDown {
					menuHoldFired = true
					fmt.Fprintf(os.Stderr, "[lotus_keyd] MENU hold 1.2s -> STOP\n")
					sendXzCmd("STOP")
				}
			case "mute_hold":
				if muteDown {
					muteHoldFired = true
					muteClicks = 0
					if muteClickTimer != nil {
						muteClickTimer.Stop()
						muteClickTimer = nil
					}
					fmt.Fprintf(os.Stderr, "[lotus_keyd] MUTE hold 1.2s -> BT_DISCONNECT\n")
					sendXzCmd("BT_DISCONNECT")
				}
			case "mute_click":
				c := muteClicks
				muteClicks = 0
				if c == 1 {
					fmt.Fprintf(os.Stderr, "[lotus_keyd] MUTE single -> BT_WAKE\n")
					sendXzCmd("BT_WAKE")
				} else if c >= 2 {
					fmt.Fprintf(os.Stderr, "[lotus_keyd] MUTE double -> BT_TOGGLE\n")
					sendXzCmd("BT_TOGGLE")
				}
				scheduleKeyWLRelease()
			case "volup_hold":
				if volUpDown {
					volUpHoldFired = true
					fmt.Fprintf(os.Stderr, "[lotus_keyd] VOL+ hold 0.8s -> MUSIC_NEXT\n")
					sendXzCmd("MUSIC_NEXT")
				}
			case "voldown_hold":
				if volDownDown {
					volDownHoldFired = true
					fmt.Fprintf(os.Stderr, "[lotus_keyd] VOL- hold 0.8s -> MUSIC_PREV\n")
					sendXzCmd("MUSIC_PREV")
				}
			}
		}
	}
}
