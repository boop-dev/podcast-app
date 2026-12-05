/* Home tab (native): continue listening (a shelf you swipe through), then new episodes. */

import { useEffect, useState } from 'react'
import { api } from '../api'
import { formatDate } from './EpisodeRow'
import { formatListen } from '../lib/stats'

export default function Home({ onPlay, refreshKey }) {
  const [resume, setResume] = useState([])
  const [fresh, setFresh] = useState([])

  useEffect(() => {
    api.listContinue().then(setResume).catch(() => {})
    api.listNew().then(setFresh).catch(() => {})
  }, [refreshKey])

  function Row({ ep, label }) {
    return (
      <div className="card list-row">
        <button className="row-main" onClick={() => onPlay(ep, ep.show_title)}>
          {ep.show_image ? <img src={ep.show_image} alt="" /> : <span className="art-empty thumb" />}
          <span className="row-text">
            <span className="row-title">{ep.title}</span>
            <span className="muted">
              {ep.show_title}
              {label ? ` · ${label}` : ''}
            </span>
          </span>
        </button>
      </div>
    )
  }

  if (resume.length === 0 && fresh.length === 0) {
    return (
      <div className="empty">
        Nothing here yet. Episodes you start, and new episodes from your shows, will show up on this tab.
      </div>
    )
  }

  return (
    <div>
      {resume.length > 0 && <h2 className="section">Continue listening</h2>}
      {resume.length > 0 && (
        <div className="shelf">
          {resume.map((ep) => {
            // A position past the length means the feed's length is wrong: then say how far in instead.
            const left = ep.duration_seconds > ep.position_seconds ? ep.duration_seconds - ep.position_seconds : 0
            return (
              <button key={ep.id} className="shelf-card" onClick={() => onPlay(ep, ep.show_title)}>
                <span className="shelf-art">
                  {ep.show_image ? <img src={ep.show_image} alt={ep.show_title} /> : <span className="art-empty" />}
                  {left > 0 && (
                    <span className="progress">
                      <span style={{ width: `${(ep.position_seconds / ep.duration_seconds) * 100}%` }} />
                    </span>
                  )}
                </span>
                <span className="row-title">{ep.title}</span>
                <span className="muted">
                  {left ? `${formatListen(Math.max(left, 60) * 1000)} left` : `${Math.round(ep.position_seconds / 60)} min in`}
                </span>
              </button>
            )
          })}
        </div>
      )}
      {fresh.length > 0 && <h2 className="section">New episodes</h2>}
      {fresh.map((ep) => (
        <Row key={ep.id} ep={ep} label={formatDate(ep.pub_date)} />
      ))}
    </div>
  )
}
