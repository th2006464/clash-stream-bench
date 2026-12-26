//go:build android

// 强制 go.mod 保留 x/mobile 依赖，gomobile bind 需要它定位绑定运行时。
package bridge

import _ "golang.org/x/mobile/bind"
