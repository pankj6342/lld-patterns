# Category C — Simulation / Game (Enriched)

**Analogy:** A board game night — shared board, pieces that know their own rules, a referee checking win conditions.

**Common skeleton:** see the main Problem Bank doc — `Board` + polymorphic `Piece` + `Game` orchestrator.

---

## 1. Tic-Tac-Toe — Easy

**Problem Statement**
Design a two-player Tic-Tac-Toe game on an N×N board (default 3×3). Players alternate placing their symbol in an empty cell; after each move, check for a win (a full row, column, or diagonal of one symbol) or a draw (board full, no winner).

**Entities / Classes**
- `Board` — grid[N][N]
- `Player` — symbol (X/O)
- `Game` (orchestrator) — board, players, currentPlayerIndex, status

**Sample Solution (Pseudocode)**
```
class Game:
    method makeMove(row, col):
        if board.grid[row][col] != EMPTY: raise InvalidMove
        board.grid[row][col] = players[currentPlayerIndex].symbol
        if checkWin(row, col): status = WON; winner = players[currentPlayerIndex]
        elif board.isFull(): status = DRAW
        else: currentPlayerIndex = (currentPlayerIndex + 1) % players.size

    method checkWin(row, col) -> boolean:
        symbol = board.grid[row][col]
        return board.rowFull(row, symbol) or board.colFull(col, symbol)
               or (row == col and board.mainDiagonalFull(symbol))
               or (row + col == N - 1 and board.antiDiagonalFull(symbol))
```
Note: `checkWin` only inspects the row/column/diagonals passing through the *last move* — never rescan the whole board.

**Common Follow-Up Questions**
- How would you generalize win-checking to an N×N board without it becoming O(N²) per move?
- How would you support undo/redo of moves?
- How would you add a simple AI opponent (minimax with alpha-beta pruning)?
- How would you support a spectator/replay mode from move history?

---

## 2. Snake and Ladder — Easy

**Problem Statement**
Design a simulation of Snake and Ladder for 2+ players on a 100-square board with a configured set of snakes and ladders. Players take turns rolling a die and moving; landing on a snake's head sends them down, landing on a ladder's base sends them up. First player to reach square 100 wins.

**Entities / Classes**
- `Board` — size, snakes (map: head → tail), ladders (map: base → top)
- `Player` — position
- `Dice` — `roll()`
- `Game` (orchestrator) — board, players, currentPlayerIndex

**Sample Solution (Pseudocode)**
```
class Game:
    method playTurn():
        player = players[currentPlayerIndex]
        roll = dice.roll()
        newPosition = player.position + roll
        if newPosition > 100:
            newPosition = player.position          // overshoot rule: no move (configurable)
        elif board.snakes.hasKey(newPosition):
            newPosition = board.snakes[newPosition]
        elif board.ladders.hasKey(newPosition):
            newPosition = board.ladders[newPosition]
        player.position = newPosition
        if newPosition == 100: declareWinner(player)
        else: currentPlayerIndex = (currentPlayerIndex + 1) % players.size
```

**Common Follow-Up Questions**
- How would you handle an overshoot past square 100 — bounce back vs. simply not moving — and how would you make that rule configurable?
- How would you support multiple dice or a configurable board size?
- How would you add a "must roll the exact number to finish" house rule?
- How would you keep this fair and simple to extend for more than 2 players?

---

## 3. Connect Four — Medium

**Problem Statement**
Design Connect Four on a 7-wide, 6-tall grid. Players drop a disc into a column; gravity applies, so it settles into the lowest empty row of that column. A player wins by connecting four of their discs in a row, column, or diagonal.

**Entities / Classes**
- `Board` — grid[6][7], per-column fill height
- `Player` — discColor
- `Game` (orchestrator)

**Sample Solution (Pseudocode)**
```
class Game:
    method dropDisc(column):
        row = board.lowestEmptyRow(column)
        if row is null: raise ColumnFull
        board.grid[row][column] = players[currentPlayerIndex].discColor
        if checkWin(row, column): status = WON
        else: currentPlayerIndex = next()

    method checkWin(row, col) -> boolean:
        color = board.grid[row][col]
        for direction in [HORIZONTAL, VERTICAL, DIAGONAL_UP, DIAGONAL_DOWN]:
            if countConsecutive(row, col, direction, color) >= 4: return true
        return false
```
As with Tic-Tac-Toe, `checkWin` scans only the four directions through the *last placed disc* — an O(1)-ish check instead of scanning the whole board.

**Common Follow-Up Questions**
- How would you generalize this to a "Connect N" variant on an arbitrary board size?
- How would you make win-checking efficient as the board grows large?
- How would you add a simple AI player?
- How would you cleanly reject a move on a full column?

---

## 4. Sudoku Validator — Medium

**Problem Statement**
Design a system that validates whether a 9×9 Sudoku board (partially or fully filled) is currently valid — no digit repeated in any row, column, or 3×3 box — and, separately, can validate whether placing a specific value at a specific cell would be legal before it's placed.

**Entities / Classes**
- `Board` — grid[9][9]
- `ValidationRule` (interface) — `isValid(board)` or `isValidPlacement(board,row,col,value)`
- Concrete rules: `RowRule`, `ColumnRule`, `BoxRule`
- `SudokuValidator` (orchestrator) — list of rules

**Sample Solution (Pseudocode)**
```
interface ValidationRule:
    isValidPlacement(board, row, col, value) -> boolean

class RowRule implements ValidationRule:
    isValidPlacement(board, row, col, value):
        return not board.row(row).contains(value)

class BoxRule implements ValidationRule:
    isValidPlacement(board, row, col, value):
        boxCells = board.getBox(row / 3, col / 3)
        return not boxCells.contains(value)

class SudokuValidator:
    rules: List<ValidationRule> = [RowRule, ColumnRule, BoxRule]

    method isValidMove(board, row, col, value) -> boolean:
        return rules.all(rule -> rule.isValidPlacement(board, row, col, value))

    method isValidBoard(board) -> boolean:
        for each filled cell (row, col, value):
            temporarily clear cell, then check isValidMove(board, row, col, value)
        return true if all pass
```

**Common Follow-Up Questions**
- How would you extend this validator into a full backtracking solver?
- How would you generalize the rule set to support variants (diagonal Sudoku, 16×16 grids)?
- How would you make repeated move-validation fast for a UI that checks after every keystroke?
- How would you support undoing an invalid entry cleanly?

---

## 5. Chess — Hard

**Problem Statement**
Design a two-player chess game: an 8×8 board, six piece types each with distinct movement rules, turn enforcement, check and checkmate detection, and move history. You can simplify by skipping special moves (castling, en passant, promotion) unless the interviewer asks for them as a follow-up.

**Entities / Classes**
- `Board` — grid[8][8] of `Piece` references
- `Piece` (abstract) — color, `canMove(board, from, to)` — overridden by `King`, `Queen`, `Rook`, `Bishop`, `Knight`, `Pawn`
- `Player` — color
- `Move` — from, to, piece, capturedPiece?
- `Game` (orchestrator) — board, players, currentPlayerIndex, moveHistory

**Sample Solution (Pseudocode)**
```
abstract class Piece:
    abstract canMove(board, from, to) -> boolean

class Rook extends Piece:
    canMove(board, from, to):
        return (sameRow(from,to) or sameColumn(from,to)) and board.pathIsClear(from, to)

class Knight extends Piece:
    canMove(board, from, to):
        return isLShapeMove(from, to)     // no path-clear check needed, knights jump

class Game:
    method makeMove(from, to):
        piece = board.get(from)
        if piece.color != players[currentPlayerIndex].color: raise NotYourTurn
        if not piece.canMove(board, from, to): raise InvalidMove
        simulatedBoard = board.copyAndApply(from, to)
        if simulatedBoard.isKingInCheck(piece.color): raise MoveLeavesKingInCheck
        board.applyMove(from, to)
        moveHistory.add(new Move(from, to, piece))
        if board.isCheckmate(opponentColor): status = WON
        else: currentPlayerIndex = next()
```

**Common Follow-Up Questions**
- How would you add castling, en passant, and pawn promotion without rewriting the core `Piece` hierarchy?
- How would you efficiently detect check and checkmate (avoid re-scanning the whole board every move)?
- How would you support full move undo and game replay from `moveHistory`?
- How would you add a per-player countdown clock (blitz/timed chess)?
