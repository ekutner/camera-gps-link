# Sony cameras bluetooth protocol
This page is a compilation of all the information I was able to find on the web
with some of my own additions, based on analyzing the bluetooth traffic between the
phone and the camera

## Other sources of information
https://gethypoxic.com/blogs/technical/sony-camera-ble-control-protocol-di-remote-control  
https://gregleeds.com/reverse-engineering-sony-camera-bluetooth/  
https://github.com/whc2001/ILCE7M3ExternalGps/blob/main/PROTOCOL_EN.md (make sure to also checkout the issues page)  
https://github.com/coral/freemote


## Scan Response Manufacturer Data 
| Offset | 	Content                                                                               |
|--------|----------------------------------------------------------------------------------------|
| [0:1]  | Manufacturer ID (0x012D = Sony)                                                        |
| [2:3]  | Device Type ID (0x0003 = Camera)                                                       |
| [4:5]  | BLE Protocol Version (0x64 = Imaging Edge  0x65 = Creator's App)	                      |  
| [6:7]  | ASCII Model Code (known values are "E1", "A1", "U1")	                                  |
| [8: ]  | Custom sony tags in 3 byte blocks with format: <Tag ID><2 byte value in little endian> |


### Known Tags
#### Tag = 0x21
| mask   | Meaning                                             |
|--------|-----------------------------------------------------|
| 0x0010 | Wifi Handover Enabled (?)                           |
| 0x0020 | Supports Wifi Handover (?)                          |
| 0x0040 | Camera Powered On  (✅)                              |
| 0x0080 | Remote Power On Enabled (✅)                         |

#### Tag = 0x22
| mask   | Meaning                                       |
|--------|-----------------------------------------------|
| 0x0002 | Remote Control Enabled (?)                    |
| 0x0004 | Remote Control Enabled (✅ in protocol 0x65)   | 
| 0x0010 | Location linking enabled (?)                  |
| 0x0020 | Location linking supported (?)                |
| 0x0040 | Camera in pairing mode  (✅)                   |
| 0x0080 | Pairing is supported (?)                      |

#### Tag = 0x23
| mask   | Meaning                                                         |
|--------|-----------------------------------------------------------------|
| 0x0001 | Push Notifications Enabled (?)                                  |
| 0x0002 | Supports Push Notifications (?)                                 |
| 0x000C | Mobile Image Transfer Enabled  (if masked result is 0x0004) (?) | 
| 0x0010 | Supports Mobile Image Transfer (?)                              |
| 0x0060 | Mobile Remote Control Enabled (if masked result is 0x0020) (?)  |
| 0x0080 | Supports Mobile Remote Control (?)                              |

Only items with ✅ have been conformed by me


## Time Service (*UUID = 8000CC00-CC00-FFFF-FFFF-FFFFFFFFFFFF*)

### Set time characteristic (UUID = 0xCC13)
Data array length is 13 bytes and all values are big endian

| Offset | Description      | Remark                                                      |
|--------|------------------|-------------------------------------------------------------|
| [0:2]  | Fixed value      | 0x0c0000                                                    |
| [3:4]  | Local Year         | (✅)                                                            |
| [5]    | Local Month        | January = 1 (✅)                                                |
| [6]    | Local Day of month | (✅)                                                            |
| [7]    | Local Hour         | 24H base (✅)                                                   |
| [8]    | Local Minutes      | (✅)                                                            |
| [9]    | Local Seconds      | (✅)                                                            |
| [10]   | DST                | Off=0x00 On=0x01                                                |
| [11]   | TZ Hours           | Signed (two's complement) hours offset from UTC, eg. UTC-6 = -6 = 0xFA (✅) |
| [12]   | TZ Minutes         | Minutes part of the offset from UTC, eg. UTC+5:30 = 30 = 0x1E (?) |

The date and time are the phone's local wall-clock time, not UTC, unlike the location data
characteristic below, which carries UTC.

For zones behind UTC, do not send 24 + hours (eg. 18 for UTC-6). The camera reads that as
UTC+18 and its clock ends up exactly one day behind. It's not known how the minutes are
encoded for zones that are behind UTC with a half hour, such as UTC-3:30.



### Set date format characteristic (UUID = 0xCC12)
Data value is a short with the following values:

| value | Description      |
|-------|------------------|
| 0x0001 | Y-D-M           |
| 0x0002 | D-M-Y           |
| 0x0003 | M-D-Y           |
| 0x0004 | M (English)-D-Y |



## Location Service (*UUID = 8000DD00-DD00-FFFF-FFFF-FFFFFFFFFFFF*)
Before sending location information the Lock location and Enable location updates 
characteristics must be set with a value of 0x01.

### Lock location characteristic (UUID = 0xDD30)
Data value is a single byte:
0x00 - Off
0x01 - On


### Enable location updates characteristic (UUID = 0xDD31)
Data value is a single byte with value 0x01
0x00 - Off
0x01 - On

### Location data characteristic (UUID = 0xDD11)
Data is a 95 byte buffer

| Offset    | Description                                                  | 	Remark                                          |
|-----------|--------------------------------------------------------------|--------------------------------------------------|
| [0:1]     | Payload Length (exclude these two bytes)                     | 0x5D = 93 bytes                                  |
| [2:4]     | Fixed Data                                                   | 0x0802FC                                         |
| [5]       | Flag of transmitting timezone offset and DST offset required | 0x03 for transmit and 0x00 for do not transmit   |
| [6:10]    | Fixed Data                                                   | 0x0000101010                                     |
| [11:14]   | Latitude (multiplied by 10000000)                            | 0x0BF79E5E = 200777310 / 10000000 = 20.077731    |
| [15:18]   | Longitude (multiplied by 10000000) 	                         | 0x41C385A7 = 1103332775 / 10000000 = 110.3332775 |
| [19:20]   | 	UTC Year                                                    | 0x07E4 = 2020                                    |
| [21]      | 	UTC Month                                                   | 0x0B = 11                                        |
| [22]      | 	UTC Day                                                     | 0x05 = 5                                         |
| [23]      | 	UTC Hour                                                    | 0x04 = 4                                         |
| [24]      | 	UTC Minute                                                  | 0x02 = 2                                         |
| [25]      | 	UTC Second                                                  | 0x2A = 42                                        |
| [26:90]   | 	Zeros  	                                                    | 0x00                                             |
| *[91:92]  | 	Difference between UTC and current timezone in minutes 	    | 0x01E0 = 480min = 8h (UTC+8)                     | 
| *[93:94]  | 	Difference for DST in current timezone in minutes           |                                                  |

Note: Fields marked by * are required only when bit 2 of byte 4 of configuration data read is 1, otherwise omitted.

### Read configuration data characteristic (UUID = 0xDD21)
Data received is a 7 byte buffer

| Offset   | Description                                                                                                         | Remark                                                     |
|----------|---------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------|
| [0:3]    | Unknown                                                                                                             | 0x0610009C                                                 |
| [4]      | Some sort of flag (If bit 2 is 1 then timezone offset and DST offset must be provided when writing coordinate data) | 0x02 & 0x02 = 1, Timezone and DST offset data are required |
| [5:6]    | Unknown                                                                                                             | 0x0000                                                     |                                                         

* I didn't use this characteristic and it's not clear that it is useful



## Camera remote control service (*UUID = 8000FF00-FF00-FFFF-FFFF-FFFFFFFFFFFF*)

### Remote command characteristic (UUID = 0xFF01)
The data for each command is as follows:

| Command              | Hex Code      |
|----------------------|---------------|
| Remote Control Probe | 0x0105        |
| Shutter Half Down    | 0x0107        |
| Shutter Half Up      | 0x0106        |
| Shutter Full Down    | 0x0109        |
| Shutter Full Up      | 0x0108        |
| AutoFocus Down       | 0x0115        |
| AutoFocus Up         | 0x0114        |
| C1 Down 	            | 0x0121        |
| C1 Up                | 0x0120        |
| Record Down          | 0x010f        |
| Record Up            | 0x010e        |
| Focus Far Down       | 0x026d[00-7f] | 
| Focus Far Up         | 0x026c00      |
| Focus Near Down      | 0x026b[00-7f] |
| Focus Near Up        | 0x026a00      |
| Zoom Wide Down       | 0x0247[10-8f] |
| Zoom Wide Up         | 0x024600      |
| Zoom Tele Down       | 0x0245[10-8f] |
| Zoom Tele Up         | 0x024400      |

**Notes:**  
* To simulate full shutter button press and release the sequence should be:  
  Shutter half down -> Shutter full down -> Shutter half up -> Shutter full up
* The values in the brackets are step size allowed for these commands
* The Remote Control Probe command can be used to test if remote control is enabled 
  in the camera. It will generate a write error if it's disabled and do nothing if enabled.


### Camera response characteristic (UUID = 0xFF02)
| Code      | Meaning                 |
|-----------|-------------------------|
| 0x023F00  | Focus lost              |
| 0x023F20  | Focus acquired          |
| 0x02A000  | Shutter ready           |
| 0x02A020  | Shutter active          |
| 0x02D500  | Video recording stopped |
| 0x02D520  | Video recording started |
| 0x02C300  | Remote control disabled |




