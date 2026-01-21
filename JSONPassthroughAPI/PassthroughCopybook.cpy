      *
      *    Simple Book Management API(PUT)               
      *
       01 UPDATE-BOOK-REQ.                                   
          03 XTITLE         PIC X(32).            
          03 STORE          PIC X(32).             
          03 PUBLISHER      PIC X(32).            
          03 JSON-REQ       PIC X(3200).            
              
       01 UPDATE-BOOK-RESP.                                  
          03 XSECTION       PIC X(32)   VALUE SPACES. 
          03 JSON-RESP      PIC X(3200) VALUE SPACES.            
