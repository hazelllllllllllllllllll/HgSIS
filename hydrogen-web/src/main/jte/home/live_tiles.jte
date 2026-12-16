@import org.hydrogen.domain.home.HomeLiveTileModels.CatalogEntry
@import org.hydrogen.domain.home.HomeLiveTileModels.LiveTileBoard
@import org.hydrogen.domain.home.HomeLiveTileModels.LiveTileView
@import org.hydrogen.domain.home.HomeLiveTileModels.TileCategory
@param LiveTileBoard board
@if(board != null && board.isVisible())
    <section id="home-live-tiles" class="ht-section" aria-labelledby="ht-section-title">
        <div class="ht-head">
            <div class="ht-head__title-group">
                <h2 id="ht-section-title" class="ht-heading">
                    <span class="icon ht-heading__icon" data-icon="grid_view" aria-hidden="true"></span>
                    <span>Live tiles</span>
                </h2>
                <span class="ht-head__count b3c-num">${board.tiles().size()} ${board.tiles().size() == 1 ? "tile" : "tiles"}</span>
            </div>
            <div class="ht-head__actions">
                @if(board.canCreateAiReport())
                    <a class="ht-ai-btn" href="/ai?newReport=1&amp;area=Home">
                        <span class="icon" data-icon="auto_awesome" aria-hidden="true"></span>
                        <span>New AI Report</span>
                    </a>
                @endif
                @if(!board.catalog().isEmpty() || board.canCreateAiReport())
                    <details class="ht-picker">
                        <summary class="ht-picker__trigger">
                            <span class="icon" data-icon="add" aria-hidden="true"></span>
                            <span>Add tile</span>
                        </summary>
                        <div class="ht-picker__menu" role="region" aria-label="Available live tiles">
                            @for(var cat : TileCategory.values())
                                !{boolean hasCat = false;
                                  for (CatalogEntry c : board.catalog()) {
                                      if (c.category() == cat) {
                                          hasCat = true;
                                          break;
                                      }
                                  }}
                                @if(hasCat)
                                    <div class="ht-picker__group">
                                        <p class="ht-picker__group-label">${cat.label()}</p>
                                        <ul class="ht-picker__list">
                                            @for(var entry : board.catalog())
                                                @if(entry.category() == cat)
                                                    <li class="ht-picker__item">
                                                        <div class="ht-picker__item-main">
                                                            <span class="icon ht-picker__item-icon" data-icon="${entry.icon()}" aria-hidden="true"></span>
                                                            <div class="ht-picker__item-text">
                                                                <strong class="ht-picker__item-title">${entry.title()}</strong>
                                                                @if(!entry.description().isEmpty())
                                                                    <span class="ht-picker__item-desc">${entry.description()}</span>
                                                                @endif
                                                            </div>
                                                        </div>
                                                        @if(entry.alreadyPinned())
                                                            <span class="ht-picker__pinned">
                                                                <span class="icon" data-icon="check" aria-hidden="true"></span>
                                                                <span>On Home</span>
                                                            </span>
                                                        @else
                                                            <form class="ht-inline-form" method="post" action="/home/tiles/add">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="tileKind" value="${entry.tileKind()}">
                                                                <input type="hidden" name="tileKey" value="${entry.tileKey()}">
                                                                <input type="hidden" name="sizeSpan" value="${entry.defaultSpan()}">
                                                                <button type="submit" class="ht-picker__add-btn">Add</button>
                                                            </form>
                                                        @endif
                                                    </li>
                                                @endif
                                            @endfor
                                        </ul>
                                    </div>
                                @endif
                            @endfor
                            @if(board.canCreateAiReport())
                                <div class="ht-picker__footer">
                                    <a class="ht-picker__ai-link" href="/ai?newReport=1&amp;area=Home">
                                        <span class="icon" data-icon="auto_awesome" aria-hidden="true"></span>
                                        <span>New AI Report</span>
                                    </a>
                                </div>
                            @endif
                        </div>
                    </details>
                @endif
            </div>
        </div>

        @if(board.tiles().isEmpty())
            <div class="ht-empty">
                <p class="ht-empty__text">No live tiles pinned yet. Use <strong>Add tile</strong> to pin status counters, operations boards, or saved reports here.</p>
            </div>
        @else
            <div class="ht-grid">
                !{int tileCount = board.tiles().size(); int idx = 0;}
                @for(var tile : board.tiles())
                    <article class="ht-tile ht-tile--tone-${tile.statusTone().cssKey()}${tile.sizeSpan() == 2 ? " ht-tile--wide" : ""}" data-tile-kind="${tile.tileKind()}">
                        <div class="ht-tile__top">
                            <span class="ht-tile__kicker">
                                <span class="icon ht-tile__icon" data-icon="${tile.icon()}" aria-hidden="true"></span>
                                <span>${tile.category().label()}</span>
                            </span>
                            <span class="ht-tile__badge ht-tile__badge--${tile.statusTone().cssKey()}">${tile.statusTone().label()}</span>
                        </div>

                        <a class="ht-tile__body" href="${tile.href()}">
                            <h3 class="ht-tile__title">${tile.title()}</h3>
                            <p class="ht-tile__value b3c-num">${tile.primaryValue()}</p>
                            @if(!tile.secondaryLine().isEmpty())
                                <p class="ht-tile__detail">${tile.secondaryLine()}</p>
                            @endif
                        </a>

                        <div class="ht-tile__foot">
                            <a class="ht-tile__open" href="${tile.href()}">
                                <span>Open</span>
                                <span class="icon" data-icon="chevron_right" aria-hidden="true"></span>
                            </a>
                            <div class="ht-tile__controls">
                                @if(tile.id() != null)
                                    @if(idx > 0)
                                        <form class="ht-inline-form" method="post" action="/home/tiles/${tile.id()}/move">
                                            @template.layout.csrf()
                                            <input type="hidden" name="direction" value="up">
                                            <button type="submit" class="ht-ctrl-btn" title="Move tile earlier" aria-label="Move ${tile.title()} earlier">
                                                <span class="icon" data-icon="arrow_upward" aria-hidden="true"></span>
                                            </button>
                                        </form>
                                    @endif
                                    @if(idx + 1 < tileCount)
                                        <form class="ht-inline-form" method="post" action="/home/tiles/${tile.id()}/move">
                                            @template.layout.csrf()
                                            <input type="hidden" name="direction" value="down">
                                            <button type="submit" class="ht-ctrl-btn" title="Move tile later" aria-label="Move ${tile.title()} later">
                                                <span class="icon" data-icon="arrow_downward" aria-hidden="true"></span>
                                            </button>
                                        </form>
                                    @endif
                                    <form class="ht-inline-form" method="post" action="/home/tiles/${tile.id()}/resize">
                                        @template.layout.csrf()
                                        <button type="submit" class="ht-ctrl-btn" title="${tile.sizeSpan() == 2 ? "Switch to standard width" : "Switch to wide tile"}" aria-label="${tile.sizeSpan() == 2 ? "Shrink " + tile.title() : "Widen " + tile.title()}">
                                            <span class="icon" data-icon="open_in_full" aria-hidden="true"></span>
                                        </button>
                                    </form>
                                    <form class="ht-inline-form" method="post" action="/home/tiles/${tile.id()}/remove">
                                        @template.layout.csrf()
                                        <button type="submit" class="ht-ctrl-btn ht-ctrl-btn--remove" title="Remove tile" aria-label="Remove ${tile.title()}">
                                            <span class="icon" data-icon="close" aria-hidden="true"></span>
                                        </button>
                                    </form>
                                @else
                                    <form class="ht-inline-form" method="post" action="/home/tiles/add">
                                        @template.layout.csrf()
                                        <input type="hidden" name="tileKind" value="${tile.tileKind()}">
                                        <input type="hidden" name="tileKey" value="${tile.tileKey()}">
                                        <input type="hidden" name="sizeSpan" value="${tile.sizeSpan()}">
                                        <button type="submit" class="ht-ctrl-pin" title="Pin layout to customize tiles" aria-label="Pin ${tile.title()} to customize">
                                            <span class="icon" data-icon="push_pin" aria-hidden="true"></span>
                                            <span>Pin</span>
                                        </button>
                                    </form>
                                @endif
                            </div>
                        </div>
                    </article>
                    !{idx++;}
                @endfor
            </div>
        @endif
    </section>
@endif
