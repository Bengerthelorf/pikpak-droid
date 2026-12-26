// Android calls a single selected SDK provider. No HTTP server, database or app credentials.
package main

import "C"

import (
	"encoding/json"
	"errors"
	"io"
	"log"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unsafe"

	"github.com/metatube-community/metatube-sdk-go/model"
	mt "github.com/metatube-community/metatube-sdk-go/provider"
)

var movies = map[string]mt.MovieFactory{}
var actors = map[string]mt.ActorFactory{}
var validID = regexp.MustCompile("^[A-Za-z0-9_-]{1,120}$")

func init() {
	// Some HTTP clients include URLs in errors. Never copy upstream logs into logcat.
	log.SetOutput(io.Discard)
	mt.RangeMovieFactory(func(name string, f mt.MovieFactory) bool { movies[name] = f; return true })
	mt.RangeActorFactory(func(name string, f mt.ActorFactory) bool { actors[name] = f; return true })
}

type request struct {
	Operation string
	Provider  string
	Value     string
}

func run(req request) (any, error) {
	if req.Operation == "catalog" {
		names := make(map[string]string)
		for name, factory := range movies {
			names[name] = factory().URL().Hostname()
		}
		for name, factory := range actors {
			names[name] = factory().URL().Hostname()
		}
		return names, nil
	}
	value := strings.TrimSpace(req.Value)
	if value == "" || len([]rune(value)) > 240 || strings.IndexFunc(value, unicode.IsControl) >= 0 {
		return nil, mt.ErrInvalidKeyword
	}
	if req.Operation == "actor" && req.Provider == "Gfriends" {
		actor := actors[req.Provider]()
		info, err := actor.GetActorInfoByID(actor.NormalizeActorID(value))
		if err != nil || info == nil || info.Name != value {
			return nil, err
		}
		return info.Images, nil
	}
	factory := movies[req.Provider]
	if factory == nil {
		return nil, mt.ErrProviderNotFound
	}
	movie := factory()
	if setter, ok := movie.(mt.RequestTimeoutSetter); ok {
		setter.SetRequestTimeout(9 * time.Second)
	}
	switch req.Operation {
	case "search":
		if searcher, ok := movie.(mt.MovieSearcher); ok {
			keyword := searcher.NormalizeMovieKeyword(value)
			if keyword == "" {
				return nil, mt.ErrInvalidKeyword
			}
			results, err := searcher.SearchMovie(keyword)
			if len(results) > 40 {
				results = results[:40]
			}
			return results, err
		}
	case "details":
		if !validID.MatchString(value) {
			return nil, mt.ErrInvalidID
		}
	default:
		return nil, mt.ErrInvalidKeyword
	}
	id := movie.NormalizeMovieID(value)
	if !validID.MatchString(id) {
		return nil, mt.ErrInvalidID
	}
	info, err := movie.GetMovieInfoByID(id)
	if info == nil || err != nil {
		return nil, err
	}
	if req.Operation == "search" {
		return []*model.MovieSearchResult{info.ToSearchResult()}, nil
	}
	if len(info.PreviewImages) > 24 {
		info.PreviewImages = info.PreviewImages[:24]
	}
	return info, nil
}

//export queryMetadata
func queryMetadata(input *C.char, size C.int) (reply *C.char) {
	defer func() {
		if recover() != nil {
			reply = C.CString("{}")
		}
	}()
	var req request
	if size <= 0 || size > 4096 || json.Unmarshal(C.GoBytes(unsafe.Pointer(input), size), &req) != nil {
		return C.CString("{}")
	}
	data, err := run(req)
	if err != nil {
		switch {
		case errors.Is(err, mt.ErrInfoNotFound), errors.Is(err, mt.ErrInvalidID), errors.Is(err, mt.ErrInvalidKeyword):
			return C.CString("{\"missing\":true}")
		default:
			return C.CString("{}")
		}
	}
	bytes, err := json.Marshal(map[string]any{"data": data})
	if err != nil || len(bytes) > 524288 {
		return C.CString("{}")
	}
	return C.CString(string(bytes))
}

func main() {}
